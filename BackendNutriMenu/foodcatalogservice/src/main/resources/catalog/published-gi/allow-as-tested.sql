DO $study$
DECLARE item record;
BEGIN
    FOR item IN
        SELECT c.conrelid::regclass AS tbl, c.conname, pg_get_expr(c.conbin, c.conrelid) AS expr
        FROM pg_constraint c
        JOIN pg_attribute a ON a.attrelid = c.conrelid AND c.conkey = ARRAY[a.attnum]
        WHERE c.conrelid = to_regclass('dishes') AND a.attname = 'cooking_method' AND c.contype = 'c'
          AND pg_get_constraintdef(c.oid) LIKE '%''SOUP_SIMMERED''%'
          AND pg_get_constraintdef(c.oid) NOT LIKE '%''AS_TESTED''%'
    LOOP
        EXECUTE format('ALTER TABLE %s DROP CONSTRAINT %I', item.tbl, item.conname);
        EXECUTE format('ALTER TABLE %s ADD CONSTRAINT %I CHECK ((%s) OR cooking_method = ''AS_TESTED'')',
                       item.tbl, item.conname, item.expr);
    END LOOP;
END $study$;
