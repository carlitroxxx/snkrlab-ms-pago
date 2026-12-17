-- Esquema previo representativo para una base EXCLUSIVA de pruebas vacía.
CREATE TABLE IF NOT EXISTS pagos (
 id BIGINT AUTO_INCREMENT PRIMARY KEY, orden_id BIGINT NOT NULL, usuario_id VARCHAR(255) NOT NULL,
 importe INT NOT NULL, moneda VARCHAR(3) NOT NULL, referencia_pago VARCHAR(32) NOT NULL,
 resultado VARCHAR(16) NOT NULL, fecha DATETIME(6) NOT NULL, intento_id CHAR(36) UNIQUE,
 tarjeta_id VARCHAR(32), proveedor VARCHAR(16),
 CONSTRAINT pagos_chk_1 CHECK (resultado IN ('APROBADO','RECHAZADO','BLOQUEADO_FRAUDE','ANULADO'))
) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS alertas_fraude (
 id BIGINT AUTO_INCREMENT PRIMARY KEY, intento_id CHAR(36) NOT NULL UNIQUE,
 referencia_pago VARCHAR(32) NOT NULL, usuario_id VARCHAR(255) NOT NULL, momento DATETIME(6) NOT NULL,
 cantidad_intentos BIGINT NOT NULL, ventana_segundos INT NOT NULL, max_intentos INT NOT NULL,
 motivo VARCHAR(255) NOT NULL, tarjeta_id VARCHAR(32)
) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS referencias_antifraude (referencia VARCHAR(32) PRIMARY KEY) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS pago_compra_guard (orden_id BIGINT PRIMARY KEY, proveedor VARCHAR(16) NOT NULL) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS webpay_intentos (
 orden_id BIGINT PRIMARY KEY, checkout_id BINARY(16) NOT NULL UNIQUE, intento_id BINARY(16) NOT NULL UNIQUE,
 usuario_id VARCHAR(255) NOT NULL, importe INT NOT NULL, buy_order VARCHAR(26) NOT NULL UNIQUE,
 session_id VARCHAR(61) NOT NULL, token VARCHAR(128) UNIQUE, url VARCHAR(2048), estado VARCHAR(24) NOT NULL,
 pago_id BIGINT, commit_iniciado BIT NOT NULL, anulacion_recibida BIT
) ENGINE=InnoDB;
