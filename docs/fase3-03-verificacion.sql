SHOW CREATE TABLE webpay_intentos;
SHOW CREATE TABLE pago_usuario_guard;
SHOW INDEX FROM webpay_intentos WHERE Key_name = 'idx_webpay_usuario_inicio';
SELECT COUNT(*) AS intentos, COUNT(fecha_inicio) AS intentos_con_fecha,
       SUM(fecha_inicio IS NULL) AS historicos_sin_fecha FROM webpay_intentos;
SELECT COUNT(*) AS bloqueados, SUM(token IS NOT NULL) AS bloqueados_con_token
FROM webpay_intentos WHERE estado = 'BLOQUEADO_FRAUDE';
SELECT COUNT(*) AS bloqueados_sin_alerta FROM webpay_intentos w
LEFT JOIN alertas_fraude a ON a.intento_id = BIN_TO_UUID(w.intento_id)
WHERE w.estado = 'BLOQUEADO_FRAUDE' AND a.id IS NULL;
