-- Solo lectura. Ejecutar en la base de Pago antes de autorizar la migración.
SELECT DATABASE() AS base_actual, VERSION() AS version_mysql;
SHOW CREATE TABLE webpay_intentos;
SHOW CREATE TABLE pagos;
SHOW CREATE TABLE alertas_fraude;
SHOW CREATE TABLE pago_compra_guard;
SELECT table_name, engine FROM information_schema.tables
WHERE table_schema = DATABASE() AND table_name IN
 ('webpay_intentos', 'pagos', 'alertas_fraude', 'pago_compra_guard', 'pago_usuario_guard');
SELECT table_name, column_name, column_type, is_nullable, column_default
FROM information_schema.columns WHERE table_schema = DATABASE()
 AND table_name IN ('webpay_intentos', 'alertas_fraude')
 AND column_name IN ('fecha_inicio', 'tarjeta_id', 'intento_id', 'estado');
SELECT table_name, constraint_name, constraint_type
FROM information_schema.table_constraints WHERE table_schema = DATABASE()
 AND table_name IN ('webpay_intentos', 'pagos', 'alertas_fraude');
SELECT 'webpay_intentos' AS tabla, COUNT(*) AS registros FROM webpay_intentos
UNION ALL SELECT 'pagos', COUNT(*) FROM pagos
UNION ALL SELECT 'alertas_fraude', COUNT(*) FROM alertas_fraude;
