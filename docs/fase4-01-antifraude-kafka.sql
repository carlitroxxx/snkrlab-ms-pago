CREATE TABLE antifraude_solicitud (
    secuencia BIGINT AUTO_INCREMENT PRIMARY KEY,
    id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL UNIQUE,
    usuario VARCHAR(255) COLLATE utf8mb4_bin NOT NULL,
    clave CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    recibida DATETIME(6) NOT NULL,
    publicada BOOLEAN NOT NULL DEFAULT FALSE,
    rechazada BOOLEAN NOT NULL DEFAULT FALSE,
    checkout_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
    consumida BOOLEAN NOT NULL DEFAULT FALSE,
    UNIQUE KEY uq_antifraude_clave (usuario, clave),
    KEY ix_antifraude_usuario (usuario, secuencia),
    KEY ix_antifraude_outbox (publicada, secuencia)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE antifraude_evento (
    secuencia BIGINT PRIMARY KEY,
    usuario VARCHAR(255) COLLATE utf8mb4_bin NOT NULL,
    recibida DATETIME(6) NOT NULL,
    procesada DATETIME(6) NOT NULL,
    resultado VARCHAR(24) NOT NULL,
    particion INT NOT NULL,
    kafka_offset BIGINT NOT NULL,
    KEY ix_antifraude_ventana (usuario, recibida, resultado),
    CONSTRAINT fk_antifraude_solicitud FOREIGN KEY (secuencia) REFERENCES antifraude_solicitud(secuencia)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE antifraude_bloqueo (
    usuario VARCHAR(255) COLLATE utf8mb4_bin PRIMARY KEY,
    bloqueado_hasta DATETIME(6) NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
