package com.snkrlab.pago.webpay;

import com.snkrlab.pago.service.ValidacionPagoService;
import java.util.List;
import java.util.UUID;
import org.springframework.http.*;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/pagos/webpay")
public class ValidacionPagoController {
    private final ValidacionPagoService validacion;
    private final WebpayService webpay;

    public ValidacionPagoController(ValidacionPagoService validacion, WebpayService webpay) {
        this.validacion = validacion;
        this.webpay = webpay;
    }

    public record Solicitud(UUID clave) {}
    public record Bloqueo(long segundosRestantes) {}

    @PostMapping("/validar")
    public ResponseEntity<ValidacionPagoService.Vista> validar(@RequestBody Solicitud solicitud,
                                                               @AuthenticationPrincipal Jwt jwt) {
        var vista = validacion.solicitar(webpay.usuario(jwt), solicitud.clave());
        var respuesta = ResponseEntity.status(switch (vista.estado()) {
            case "BLOQUEADO" -> 429;
            case "PENDIENTE" -> 202;
            default -> 200;
        }).cacheControl(CacheControl.noStore());
        if (vista.segundosRestantes() > 0)
            respuesta.header(HttpHeaders.RETRY_AFTER, Long.toString(vista.segundosRestantes()));
        return respuesta.body(vista);
    }

    @GetMapping("/validar/{id}")
    public ResponseEntity<ValidacionPagoService.Vista> consultar(@PathVariable UUID id, @AuthenticationPrincipal Jwt jwt) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(validacion.consultar(webpay.usuario(jwt), id));
    }

    @GetMapping("/bloqueo")
    public ResponseEntity<Bloqueo> bloqueo(@AuthenticationPrincipal Jwt jwt) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(new Bloqueo(validacion.bloqueoRestante(webpay.usuario(jwt))));
    }

    @PutMapping("/validar/{id}/checkout/{checkout}")
    public ResponseEntity<Void> vincular(@PathVariable UUID id, @PathVariable UUID checkout,
                                       @AuthenticationPrincipal Jwt jwt) {
        validacion.vincular(webpay.usuario(jwt), id, checkout);
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }

    @GetMapping("/antifraude/eventos")
    public ResponseEntity<List<ValidacionPagoService.Evento>> eventos() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(validacion.recientes());
    }
}
