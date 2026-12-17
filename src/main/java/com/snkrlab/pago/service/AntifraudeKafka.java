package com.snkrlab.pago.service;

import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.scheduling.annotation.*;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.backoff.FixedBackOff;

@Component
@EnableScheduling
public class AntifraudeKafka {
    private static final Logger LOG = LoggerFactory.getLogger(AntifraudeKafka.class);
    private final JdbcTemplate db;
    private final KafkaTemplate<String, String> kafka;
    private final TransactionTemplate tx;
    private final ValidacionPagoService servicio;

    public AntifraudeKafka(JdbcTemplate db, KafkaTemplate<String, String> kafka,
                          PlatformTransactionManager manager, ValidacionPagoService servicio) {
        this.db = db;
        this.kafka = kafka;
        this.tx = new TransactionTemplate(manager);
        this.tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.servicio = servicio;
    }

    @Bean
    DefaultErrorHandler erroresAntifraudeKafka() {
        return new DefaultErrorHandler(new FixedBackOff(1000, FixedBackOff.UNLIMITED_ATTEMPTS));
    }

    @Scheduled(fixedDelay = 150)
    public void publicar() {
        try {
            for (int i = 0; i < 20; i++) {
                if (!Boolean.TRUE.equals(tx.execute(status -> publicarUno()))) return;
            }
        } catch (RuntimeException ex) {
            LOG.warn("Publicación antifraude pendiente. Se reintentará.");
        }
    }

    private boolean publicarUno() {
        // No publicar una solicitud posterior mientras la previa del usuario no tenga acuse.
        var filas = db.query("""
            SELECT s.secuencia,s.usuario,s.id FROM antifraude_solicitud s
            WHERE s.publicada=FALSE AND NOT EXISTS (
                SELECT 1 FROM antifraude_solicitud p
                WHERE p.usuario=s.usuario AND p.secuencia<s.secuencia AND p.publicada=FALSE)
            ORDER BY s.secuencia LIMIT 1 FOR UPDATE SKIP LOCKED
            """, (r, i) -> new Pendiente(r.getLong(1), r.getString(2), r.getString(3)));
        if (filas.isEmpty()) return false;
        var p = filas.getFirst();
        try {
            kafka.send(ValidacionPagoService.TOPICO, p.usuario(), p.id()).get(10, TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Publicación interrumpida.");
        } catch (Exception ex) {
            throw new IllegalStateException("Kafka no confirmó la publicación.");
        }
        db.update("UPDATE antifraude_solicitud SET publicada=TRUE WHERE secuencia=?", p.secuencia());
        return true;
    }

    @KafkaListener(id = "intentosPago", idIsGroup = false, topics = ValidacionPagoService.TOPICO)
    public void recibir(ConsumerRecord<String, String> evento) {
        if (evento.key() == null || evento.key().isBlank() || evento.key().length() > 255
                || evento.value() == null || evento.value().length() != 36) return;
        UUID id;
        try { id = UUID.fromString(evento.value()); }
        catch (IllegalArgumentException ex) { return; }
        servicio.procesar(evento.key(), id, evento.partition(), evento.offset());
    }

    private record Pendiente(long secuencia, String usuario, String id) {}
}
