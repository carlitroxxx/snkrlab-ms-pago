package com.snkrlab.pago.webpay;

import jakarta.servlet.http.HttpServletRequest;
import java.util.Arrays;
import java.util.List;
import org.slf4j.Logger;

/** Solo metadatos de una lista fija; nunca URL, valores, cabeceras libres ni excepciones. */
final class RetornoWebpayDiagnostico {
    private static final List<String> CAMPOS =
        List.of("token_ws", "TBK_TOKEN", "TBK_ORDEN_COMPRA", "TBK_ID_SESION");

    private RetornoWebpayDiagnostico() {}

    static void recibido(Logger log, HttpServletRequest request) {
        log.info("webpay_retorno motivo=RECIBIDO {}", metadatos(request));
    }

    static void rechazado(Logger log, HttpServletRequest request, String motivo) {
        // motivo se construye exclusivamente con constantes del controlador.
        log.warn("webpay_retorno http=400 motivo={} {}", motivo, metadatos(request));
    }

    static String metadatos(HttpServletRequest request) {
        String metodo = switch (request.getMethod()) {
            case "GET" -> "GET";
            case "POST" -> "POST";
            default -> "OTRO";
        };
        String tipo = "AUSENTE";
        if (request.getContentType() != null) {
            String base = request.getContentType().split(";", 2)[0].trim().toLowerCase(java.util.Locale.ROOT);
            tipo = switch (base) {
                case "application/x-www-form-urlencoded", "application/json", "multipart/form-data", "text/plain" -> base;
                default -> "OTRO";
            };
        }
        var salida = new StringBuilder("metodo=").append(metodo).append(" content_type=").append(tipo);
        for (String campo : CAMPOS) {
            var valores = request.getParameterValues(campo);
            salida.append(' ').append(campo).append("={");
            if (valores == null) {
                salida.append("presente=false");
            } else {
                salida.append("presente=true,cantidad=").append(valores.length)
                    .append(",duplicado=").append(valores.length > 1)
                    .append(",vacios=").append(Arrays.stream(valores).filter(v -> v == null || v.isBlank()).count())
                    .append(",longitudes=").append(Arrays.stream(valores).limit(8)
                        .map(v -> v == null ? -1 : v.length()).toList());
                if (valores.length > 8) salida.append(",longitudes_truncadas=true");
            }
            salida.append('}');
        }
        return salida.toString();
    }
}
