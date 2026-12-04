"""Measure holdout retrieval and prepare a paired Gemini answer evaluation."""

import argparse
import csv
import hashlib
import json
import statistics
import time
from pathlib import Path

from rag_app.config import ROOT, Settings
from rag_app.gemini_provider import GeminiClient, ProviderFailure
from rag_app.provider import create_provider
from rag_app.retrieval import Retriever
from rag_app.store import Store


PROMPT = (
    "Trả lời câu hỏi kiến thức chung bằng tiếng Việt, đúng trọng tâm. "
    "Nếu câu hỏi quy chiếu đến tài liệu, hãy dùng đoạn tài liệu được cung cấp "
    "hoặc kiến thức bạn thực sự biết về tài liệu đó. Nêu rõ khi chưa đủ thông tin. "
    "Không tạo trích dẫn, số liệu hoặc khuyến nghị cá nhân thiếu căn cứ."
)


def write_json(path, data):
    path.write_text(json.dumps(data, ensure_ascii=False, indent=2), encoding="utf-8")


def evaluate_retrieval(cases, retriever, vectors, min_dense):
    by_mode = {}
    for mode in ("lexical", "dense", "hybrid"):
        rows = []
        for case, vector in zip(cases, vectors, strict=True):
            started = time.perf_counter()
            hits = retriever.search(case["question"], top_k=5, mode=mode,
                                    query_vector=vector, min_dense=min_dense)
            elapsed = round((time.perf_counter() - started) * 1000, 3)
            rank = next((i for i, hit in enumerate(hits, 1)
                         if hit.chunk.source_id == case["gold_source"]
                         and case["gold_section"] in hit.chunk.section), None)
            rows.append({
                "id": case["id"], "group": case["group"], "question": case["question"],
                "gold_source": case["gold_source"], "gold_section": case["gold_section"],
                "rank": rank, "search_ms": elapsed,
                "hits": [{"id": h.chunk.id, "source": h.chunk.source_id,
                          "section": h.chunk.section} for h in hits],
            })
        by_mode[mode] = {
            "hit_at_1_count": sum(row["rank"] == 1 for row in rows),
            "hit_at_3_count": sum(1 <= (row["rank"] or 6) <= 3 for row in rows),
            "hit_at_5_count": sum(row["rank"] is not None for row in rows),
            "mrr_at_5": statistics.mean(1 / row["rank"] if row["rank"] else 0 for row in rows),
            "median_search_ms": statistics.median(row["search_ms"] for row in rows),
            "rows": rows,
        }
    return by_mode


def generate_answer(client, model, question, hits):
    context = "\n\n".join(
        f"[{i}] {hit.chunk.title} — {hit.chunk.section}\n{hit.chunk.text}"
        for i, hit in enumerate(hits, 1)
    )
    config = {"maxOutputTokens": 600, "temperature": 0}
    if model.startswith("gemini-3"):
        config["thinkingConfig"] = {"thinkingLevel": "minimal"}
    started = time.perf_counter()
    response = client.post(model, "generateContent", {
        "systemInstruction": {"parts": [{"text": PROMPT}]},
        "contents": [{"role": "user", "parts": [
            {"text": f"Câu hỏi: {question}\n\nTài liệu được cung cấp:\n{context}"}
        ]}],
        "generationConfig": config,
        "store": False,
    })
    candidates = response.get("candidates", [])
    candidate = candidates[0] if candidates else {}
    answer = "".join(part.get("text", "") for part in candidate.get("content", {}).get("parts", [])
                     if not part.get("thought")).strip()
    if not response.get("responseId") or not answer or candidate.get("finishReason") != "STOP":
        raise ProviderFailure("Gemini không trả về câu trả lời hoàn chỉnh có ID.")
    return {"answer": answer, "latency_ms": round((time.perf_counter() - started) * 1000),
            "response_id": response["responseId"], "usage": response.get("usageMetadata", {}),
            "context_ids": [hit.chunk.id for hit in hits]}


def export_review(output, cases, answers):
    def spreadsheet_text(value):
        return "'" + value if value.lstrip().startswith(("=", "+", "-", "@")) else value

    with (output / "blind-review.csv").open("w", newline="", encoding="utf-8-sig") as file:
        fields = ["id", "question", "gold_source", "gold_section", "required_claims",
                  "answer_A", "answer_B", "A_correct_0_or_1", "B_correct_0_or_1", "notes"]
        writer = csv.writer(file)
        writer.writerow(fields)
        mapping = {}
        knowledge = [case for case in cases if case["group"] == "knowledge"]
        for i, case in enumerate(knowledge):
            pair = answers.get(case["id"], {})
            if len(pair) != 2:
                continue
            variants = ("rag", "baseline") if i % 2 else ("baseline", "rag")
            mapping[case["id"]] = dict(zip(("A", "B"), variants, strict=True))
            values = [case["id"], case["question"], case["gold_source"], case["gold_section"],
                      case["gold_claims"], *(pair[variant]["answer"] for variant in variants)]
            writer.writerow([*(spreadsheet_text(value) for value in values), "", "", ""])
    write_json(output / "review-key.json", mapping)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", required=True, type=Path)
    parser.add_argument("--cached-query-vectors", type=Path,
                        help="Existing query vectors from the same embedding configuration")
    parser.add_argument("--generate", action="store_true", help="Call Gemini for both answer variants")
    args = parser.parse_args()
    settings = Settings()
    store = Store.from_settings(settings)
    retriever = Retriever(store, chroma_path=store.path)
    if (retriever.metadata.get("mode") != "hybrid"
            or retriever.metadata.get("embedding_identity") != settings.embedding_identity):
        parser.error("A hybrid index matching the configured embedding model is required.")
    dataset = ROOT / "evals" / "expanded_questions.json"
    dataset_bytes = dataset.read_bytes()
    digest = hashlib.sha256(dataset_bytes).hexdigest()
    if digest != dataset.with_suffix(".sha256").read_text().strip():
        parser.error("Evaluation dataset checksum differs from the frozen dataset.")
    cases = [c for c in json.loads(dataset_bytes)["cases"] if c["split"] == "holdout"
             and c.get("gold_source") and c.get("gold_section") and not c.get("history_questions")]
    if args.cached_query_vectors:
        cache_bytes = args.cached_query_vectors.read_bytes()
        cache = json.loads(cache_bytes)
        vectors = [cache[case["question"]] for case in cases]
        cache_digest = hashlib.sha256(cache_bytes).hexdigest()
    else:
        provider = create_provider(settings)
        try:
            vectors = provider.embed([case["question"] for case in cases])
        finally:
            provider.close()
        cache_digest = None
    args.output.mkdir(parents=True, exist_ok=True)
    modes = evaluate_retrieval(cases, retriever, vectors, settings.min_dense_score)
    metadata = {
        "dataset_sha256": digest, "index_revision": retriever.metadata["revision"],
        "chunks": len(retriever.chunks), "embedding_identity": settings.embedding_identity,
        "query_cache_sha256": cache_digest, "cases": len(cases), "top_k": 5,
        "min_dense_score": settings.min_dense_score,
    }
    write_json(args.output / "retrieval.json", {**metadata, "modes": modes})
    print(json.dumps({mode: {k: v for k, v in metrics.items() if k != "rows"}
                      for mode, metrics in modes.items()}, indent=2), flush=True)
    if not args.generate:
        return
    if settings.answer_mode != "gemini" or not settings.has_key:
        parser.error("Configure a Gemini key in ai-service/.env.")
    raw_path = args.output / "paired-answers.json"
    run = {**metadata, "model": settings.gemini_model, "prompt": PROMPT, "answers": {}}
    if raw_path.exists():
        previous = json.loads(raw_path.read_text(encoding="utf-8"))
        if any(previous.get(k) != v for k, v in run.items() if k != "answers"):
            parser.error("Previous answer run differs. Select a new output folder.")
        run = previous
    client = GeminiClient(settings)
    try:
        for i, (case, vector) in enumerate(zip(cases, vectors, strict=True)):
            if case["group"] != "knowledge":
                continue
            pair = run["answers"].setdefault(case["id"], {})
            hits = retriever.search(case["question"], top_k=5, mode="hybrid",
                                    query_vector=vector, min_dense=settings.min_dense_score)
            variants = (("baseline", []), ("rag", hits))
            for variant, context in (variants[::-1] if i % 2 else variants):
                if variant not in pair:
                    pair[variant] = generate_answer(client, settings.gemini_model,
                                                    case["question"], context)
                    write_json(raw_path, run)
            print(case["id"], "paired", flush=True)
    except ProviderFailure as error:
        parser.exit(1, f"Gemini: {error}\nRerun the same command to resume.\n")
    finally:
        client.close()
        export_review(args.output, cases, run["answers"])


if __name__ == "__main__":
    main()
