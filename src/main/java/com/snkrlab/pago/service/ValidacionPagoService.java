package com.snkrlab.pago.service;

import com.snkrlab.pago.model.AlertaFraude;
import com.snkrlab.pago.repository.AlertaFraudeRepository;
import com.snkrlab.pago.webpay.UsuarioPagoGuard;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@Service
public class ValidacionPagoService {
    public static final String TOPICO = "intentos_pago";
    private static final long VENTANA = 10, BLOQUEO = 30, VIGENCIA = 60;
    private final JdbcTemplate db;
    private final UsuarioPagoGuard guard;
    private final AlertaFraudeRepository alertas;
    private final Clock reloj;

    public record Vista(UUID id, String estado, long segundosRestantes) {}
    public record Evento(Instant fecha, String resultado, int particion, String offset, String idCliente) {}
    private record Solicitud(long secuencia, UUID id, LocalDateTime recibida, String checkout,
                             boolean consumida, boolean rechazada, String resultado) {}

    public ValidacionPagoService(JdbcTemplate db, UsuarioPagoGuard guard, AlertaFraudeRepository alertas, Clock reloj) {
        this.db = db;
        this.guard = guard;
        this.alertas = alertas;
        this.reloj = reloj;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Vista solicitar(String usuario, UUID clave) {
        if (clave == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Falta la clave del intento.");
        guard.reservar(usuario);
        var existente = buscar(usuario, "s.clave", clave);
        if (existente != null) return vista(usuario, existente);
        long restante = bloqueoRestante(usuario);
        var id = UUID.randomUUID();
        db.update("INSERT INTO antifraude_solicitud(id,usuario,clave,recibida,publicada,rechazada) VALUES (?,?,?,?,?,?)",
                id.toString(), usuario, clave.toString(), ahora(), restante > 0, restante > 0);
        if (restante > 0) return new Vista(id, "BLOQUEADO", restante);
        return new Vista(id, "PENDIENTE", 0);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Vista consultar(String usuario, UUID id) {
        guard.reservar(usuario);
        var solicitud = buscar(usuario, "s.id", id);
        if (solicitud == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        return vista(usuario, solicitud);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void vincular(String usuario, UUID id, UUID checkout) {
        guard.reservar(usuario);
        var solicitud = exigir(usuario, id, checkout, false);
        if (solicitud.checkout() == null)
            db.update("UPDATE antifraude_solicitud SET checkout_id=? WHERE secuencia=?", checkout.toString(), solicitud.secuencia());
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void consumirPermiso(String usuario, UUID id, UUID checkout) {
        guard.reservar(usuario);
        var solicitud = exigir(usuario, id, checkout, true);
        db.update("UPDATE antifraude_solicitud SET consumida=TRUE WHERE secuencia=?", solicitud.secuencia());
    }

    private Solicitud exigir(String usuario, UUID id, UUID checkout, boolean vinculado) {
        var s = id == null ? null : buscar(usuario, "s.id", id);
        if (s == null || checkout == null || !"AUTORIZADO".equals(vista(usuario, s).estado())
                || (s.checkout() == null ? vinculado : !s.checkout().equals(checkout.toString())))
            throw new ResponseStatusException(HttpStatus.PRECONDITION_FAILED,
                    "La autorización de compra ya no está disponible. Valida de nuevo desde el carrito.");
        return s;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void procesar(String usuario, UUID id, int particion, long offset) {
        if (buscar(usuario, "s.id", id) == null) return;
        guard.reservar(usuario);
        var solicitud = buscar(usuario, "s.id", id);
        if (solicitud.rechazada() || solicitud.resultado() != null) return;
        if (pendientes(usuario, solicitud.secuencia() - 1) > 0)
            throw new IllegalStateException("Falta procesar una validación anterior.");
        var procesada = ahora();
        String resultado = "DENEGADO_BLOQUEO";
        var hastaAnterior = bloqueadoHasta(usuario);
        if (hastaAnterior == null || !solicitud.recibida().isBefore(hastaAnterior)) {
            long cantidad = db.queryForObject("""
                SELECT COUNT(*) FROM antifraude_evento
                WHERE usuario=? AND recibida>? AND recibida<=? AND resultado<>'DENEGADO_BLOQUEO'
                """, Long.class, usuario, solicitud.recibida().minusSeconds(VENTANA), solicitud.recibida()) + 1;
            resultado = cantidad >= 3 ? "BLOQUEADO" : "AUTORIZADO";
            if (cantidad >= 3) {
                var hasta = procesada.plusSeconds(BLOQUEO);
                db.update("""
                    INSERT INTO antifraude_bloqueo(usuario,bloqueado_hasta) VALUES (?,?)
                    ON DUPLICATE KEY UPDATE bloqueado_hasta=?
                    """, usuario, hasta, hasta);
                var alerta = new AlertaFraude();
                alerta.setIntentoId(id);
                alerta.setReferenciaPago("KAFKA_WEBPAY");
                alerta.setUsuarioId(usuario);
                alerta.setMomento(procesada);
                alerta.setCantidadIntentos(cantidad);
                alerta.setVentanaSegundos((int) VENTANA);
                alerta.setMaxIntentos(3);
                alerta.setMotivo("Tres intentos de pago procesados por Kafka en menos de diez segundos");
                alertas.save(alerta);
            }
        }
        db.update("""
            INSERT INTO antifraude_evento(secuencia,usuario,recibida,procesada,resultado,particion,kafka_offset)
            VALUES (?,?,?,?,?,?,?)
            """, solicitud.secuencia(), usuario, solicitud.recibida(), procesada, resultado, particion, offset);
    }

    public List<Evento> recientes() {
        final MessageDigest sha256;
        try {
            sha256 = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 no está disponible.", e);
        }

        return db.query("""
            SELECT procesada,resultado,particion,kafka_offset,usuario FROM antifraude_evento
            ORDER BY procesada DESC,secuencia DESC LIMIT 50
            """, (r, i) -> {
            byte[] hash = sha256.digest(r.getString("usuario").getBytes(StandardCharsets.UTF_8));
            String idCliente = HexFormat.of().formatHex(hash).substring(0, 12);
            return new Evento(r.getObject("procesada", LocalDateTime.class).toInstant(ZoneOffset.UTC),
                    r.getString("resultado"), r.getInt("particion"), r.getString("kafka_offset"), idCliente);
        });
    }

    private Solicitud buscar(String usuario, String columna, UUID clave) {
        // La columna se elige exclusivamente en los llamadores privados.
        return db.query("""
            SELECT s.secuencia,s.id,s.recibida,s.checkout_id,s.consumida,s.rechazada,e.resultado
            FROM antifraude_solicitud s LEFT JOIN antifraude_evento e ON e.secuencia=s.secuencia
            WHERE s.usuario=? AND
            """ + columna + "=?", (r, i) -> new Solicitud(r.getLong(1), UUID.fromString(r.getString(2)),
                r.getObject(3, LocalDateTime.class), r.getString(4), r.getBoolean(5), r.getBoolean(6), r.getString(7)),
            usuario, clave.toString()).stream().findFirst().orElse(null);
    }

    private Vista vista(String usuario, Solicitud s) {
        long restante = bloqueoRestante(usuario);
        if (restante > 0) return new Vista(s.id(), "BLOQUEADO", restante);
        if (s.rechazada()) return new Vista(s.id(), "NO_VIGENTE", 0);
        if (s.resultado() == null) return new Vista(s.id(), "PENDIENTE", 0);
        long ultima = db.queryForObject("SELECT MAX(secuencia) FROM antifraude_solicitud WHERE usuario=?", Long.class, usuario);
        boolean vigente = "AUTORIZADO".equals(s.resultado()) && !s.consumida()
                && s.secuencia() == ultima && s.recibida().plusSeconds(VIGENCIA).isAfter(ahora())
                && pendientes(usuario, ultima) == 0;
        return new Vista(s.id(), vigente ? "AUTORIZADO" : "NO_VIGENTE", 0);
    }

    private long pendientes(String usuario, long hasta) {
        return db.queryForObject("""
            SELECT COUNT(*) FROM antifraude_solicitud s LEFT JOIN antifraude_evento e ON e.secuencia=s.secuencia
            WHERE s.usuario=? AND s.secuencia<=? AND s.rechazada=FALSE AND e.secuencia IS NULL
            """, Long.class, usuario, hasta);
    }

    private LocalDateTime bloqueadoHasta(String usuario) {
        var hasta = db.query("SELECT bloqueado_hasta FROM antifraude_bloqueo WHERE usuario=?",
                (r, i) -> r.getObject(1, LocalDateTime.class), usuario);
        return hasta.isEmpty() ? null : hasta.getFirst();
    }

    public long bloqueoRestante(String usuario) {
        var hasta = bloqueadoHasta(usuario);
        if (hasta == null) return 0;
        var diferencia = Duration.between(ahora(), hasta);
        return diferencia.isNegative() ? 0 : diferencia.getSeconds() + (diferencia.getNano() > 0 ? 1 : 0);
    }

    private LocalDateTime ahora() {
        return LocalDateTime.ofInstant(reloj.instant(), ZoneOffset.UTC).truncatedTo(ChronoUnit.MICROS);
    }
}
