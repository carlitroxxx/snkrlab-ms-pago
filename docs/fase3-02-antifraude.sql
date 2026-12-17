-- Aplicación MANUAL, una sola vez, con Pago y Carrito detenidos y respaldo verificado.
-- Prerrequisito: esquema Webpay vigente, incluida anulacion_recibida y tarjeta_id nullable.
-- MySQL 8 / InnoDB. El DDL hace commit implícito. Revisar fase3-01-revision.sql primero.
-- Los históricos conservan NULL. No hay DEFAULT ni actualización de fechas anteriores.
ALTER TABLE webpay_intentos
    ADD COLUMN fecha_inicio DATETIME(6) NULL,
    ADD INDEX idx_webpay_usuario_inicio (usuario_id, fecha_inicio);

CREATE TABLE pago_usuario_guard (
    usuario_id VARCHAR(255) NOT NULL PRIMARY KEY
) ENGINE=InnoDB;

-- alertas_fraude conserva su UNIQUE(intento_id) CHAR(36), datos e índices históricos.
-- Webpay escribe tarjeta_id=NULL y referencia_pago=buy_order.
-- BLOQUEADO_FRAUDE cabe en webpay_intentos.estado VARCHAR(24).
-- El intento bloqueado no crea una fila en pagos ni requiere modificar su CHECK.
-- No se cambian claves foráneas ni la tabla referencias_antifraude.
