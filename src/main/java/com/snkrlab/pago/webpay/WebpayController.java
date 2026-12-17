package com.snkrlab.pago.webpay;
import java.net.URI;
import java.util.Map;
import java.util.Set;
import org.springframework.web.bind.annotation.*;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.http.*;
import org.springframework.beans.factory.annotation.Value;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;

@RestController
@RequestMapping("/api/v1/pagos/webpay")
public class WebpayController {
    private static final Logger LOG=LoggerFactory.getLogger(WebpayController.class);
    private static final Set<String> CAMPOS=Set.of("token_ws","TBK_TOKEN","TBK_ORDEN_COMPRA","TBK_ID_SESION");
    private final WebpayService service;
    private final URI frontend;
    public WebpayController(WebpayService service,@Value("${app.webpay.frontend-url}") String frontend) {
        this.service=service; this.frontend=URI.create(frontend);
        if (!this.frontend.isAbsolute() || !("https".equals(this.frontend.getScheme()) ||
            ("http".equals(this.frontend.getScheme()) && "localhost".equals(this.frontend.getHost()))))
            throw new IllegalArgumentException("URL frontend invalida");
    }
    @PostMapping("/transacciones")
    public ResponseEntity<WebpayService.Vista> crear(@RequestBody WebpayService.Solicitud solicitud,@AuthenticationPrincipal Jwt jwt) {
        // La reserva y la alerta hicieron commit antes de devolver el error HTTP.
        var vista = service.crear(solicitud,jwt);
        return ResponseEntity.status("BLOQUEADO_FRAUDE".equals(vista.estado()) ? 429 : 200)
            .cacheControl(CacheControl.noStore()).body(vista);
    }
    @GetMapping("/ordenes/{id}")
    public WebpayService.Vista consultar(@PathVariable Long id,@AuthenticationPrincipal Jwt jwt) {
        return service.consultar(id,jwt,false);
    }
    @PostMapping("/ordenes/{id}/sincronizacion")
    public WebpayService.Vista sincronizar(@PathVariable Long id,@AuthenticationPrincipal Jwt jwt) {
        return service.consultar(id,jwt,true);
    }
    @RequestMapping(value="/retorno",method={RequestMethod.GET,RequestMethod.POST})
    public ResponseEntity<Void> retorno(@RequestParam MultiValueMap<String,String> parametros, HttpServletRequest request) {
        RetornoWebpayDiagnostico.recibido(LOG,request);
        var formulario=new LinkedMultiValueMap<String,String>();
        for (String campo:CAMPOS) {
            var valores=parametros.get(campo);
            if (valores==null) continue;
            // Mantener los mismos controles que Carrito, incluso en acceso directo a Pago.
            if (valores.size()!=1 || (valores.getFirst()!=null && valores.getFirst().length()>128)) {
                String motivo=valores.size()!=1 ? "PARAMETRO_DUPLICADO_O_SIN_VALOR" :
                    "PARAMETRO_DEMASIADO_LARGO";
                RetornoWebpayDiagnostico.rechazado(LOG,request,motivo+":"+campo);
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Retorno invalido.");
            }
            String valor=valores.getFirst();
            if (valor==null || valor.isBlank()) continue;
            formulario.add(campo,valor);
        }
        if (formulario.isEmpty()) {
            RetornoWebpayDiagnostico.rechazado(LOG,request,"SIN_PARAMETROS_RECONOCIDOS");
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        // Reducir el mapa solo cuando se han validado todos los valores.
        Map<String,String> params=formulario.toSingleValueMap();
        try {
            service.retornar(params);
        } catch (ResponseStatusException ex) {
            if (ex.getStatusCode().value()==400) {
                String motivo=switch (java.util.Objects.toString(ex.getReason(),"")) {
                    case "Retorno desconocido." -> params.get("TBK_TOKEN")!=null ? "TOKEN_ANULACION_DESCONOCIDO" :
                        params.get("token_ws")!=null ? "TOKEN_NORMAL_DESCONOCIDO" :
                        params.get("TBK_ORDEN_COMPRA")==null || params.get("TBK_ID_SESION")==null ?
                            "CORRELACION_AUSENTE_O_INCOMPLETA" : "CORRELACION_DESCONOCIDA";
                    case "Anulacion no correlacionada." ->
                        params.get("TBK_ORDEN_COMPRA")==null || params.get("TBK_ID_SESION")==null ?
                            "ANULACION_SIN_CORRELACION_COMPLETA" : "ANULACION_NO_CORRELACIONADA";
                    default -> "RETORNO_RECHAZADO";
                };
                RetornoWebpayDiagnostico.rechazado(LOG,request,motivo);
            }
            throw ex;
        }
        return ResponseEntity.status(303).location(frontend).cacheControl(CacheControl.noStore())
            .header("Referrer-Policy","no-referrer").build();
    }
}
