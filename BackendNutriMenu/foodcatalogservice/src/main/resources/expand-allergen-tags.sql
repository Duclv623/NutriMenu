DO $allergens$
DECLARE item record;
BEGIN
    FOR item IN
        SELECT c.conrelid::regclass AS tbl, c.conname, a.attname, pg_get_expr(c.conbin, c.conrelid) AS expr
        FROM pg_constraint c
        JOIN pg_attribute a ON a.attrelid = c.conrelid AND c.conkey = ARRAY[a.attnum]
        JOIN (VALUES ('dish_medical_tags', 'medical_tag'), ('ingredient_allergens', 'allergen_tag')) AS target(tbl, col)
          ON c.conrelid = to_regclass(target.tbl) AND a.attname = target.col
        WHERE c.contype = 'c' AND pg_get_constraintdef(c.oid) LIKE '%''ALLERGEN_EGG''%'
          AND pg_get_constraintdef(c.oid) NOT LIKE '%''ALLERGEN_FISH''%'
    LOOP
        EXECUTE format('ALTER TABLE %s DROP CONSTRAINT %I', item.tbl, item.conname);
        EXECUTE format('ALTER TABLE %s ADD CONSTRAINT %I CHECK ((%s) OR %I IN (''ALLERGEN_FISH'', ''ALLERGEN_NUT'', ''ALLERGEN_WHEAT''))',
                       item.tbl, item.conname, item.expr, item.attname);
    END LOOP;
END $allergens$;
