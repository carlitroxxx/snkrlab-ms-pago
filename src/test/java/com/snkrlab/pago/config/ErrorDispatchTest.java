package com.snkrlab.pago.config;
import com.snkrlab.pago.repository.AlertaFraudeRepository;
import com.snkrlab.pago.service.ValidacionPagoService;
import com.snkrlab.pago.webpay.UsuarioPagoGuard;
import org.junit.jupiter.api.*;
import org.mockito.ArgumentMatchers;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import java.net.*;
import java.net.http.*;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.*;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.http.HttpStatus;
import tools.jackson.databind.json.JsonMapper;

class ErrorDispatchTest {
    private static final String USUARIO = "cognito:cliente-ñ";
    private static final String OTRO_USUARIO = "otro-cliente";
    static ConfigurableApplicationContext context;
    static String base;
    @Configuration(proxyBeanMethods=false)
    @EnableAutoConfiguration(excludeName="org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration")
    @Import({TestSecurity.class, Probe.class, com.snkrlab.pago.webpay.WebpayController.class,
        com.snkrlab.pago.webpay.ValidacionPagoController.class})
    static class App {
        @Bean ValidacionPagoService validacion() {
            var db = mock(JdbcTemplate.class);
            when(db.query(contains("FROM antifraude_evento"),
                    ArgumentMatchers.<RowMapper<ValidacionPagoService.Evento>>any())).thenAnswer(invocacion -> {
                RowMapper<ValidacionPagoService.Evento> mapper = invocacion.getArgument(1);
                return List.of(
                    mapper.mapRow(filaEvento(USUARIO, "9007199254740993"), 0),
                    mapper.mapRow(filaEvento(USUARIO, "16"), 1),
                    mapper.mapRow(filaEvento(OTRO_USUARIO, "15"), 2)
                );
            });
            return new ValidacionPagoService(db, mock(UsuarioPagoGuard.class),
                    mock(AlertaFraudeRepository.class), Clock.systemUTC());
        }
        @Bean com.snkrlab.pago.webpay.WebpayService service() {
            return new com.snkrlab.pago.webpay.WebpayService(
                mock(com.snkrlab.pago.webpay.WebpayRepository.class),
                mock(com.snkrlab.pago.repository.PagoRepository.class),
                mock(com.snkrlab.pago.webpay.WebpayGateway.class),
                mock(com.snkrlab.pago.webpay.OrdenConsultaClient.class),
                mock(com.snkrlab.pago.webpay.CompraGuard.class),
                mock(com.snkrlab.pago.webpay.UsuarioPagoGuard.class),
                mock(com.snkrlab.pago.service.ValidacionPagoService.class),
                mock(org.springframework.transaction.PlatformTransactionManager.class),
                "http://localhost/retorno","https://cognito.example");
        }
    }
    @Configuration
    static class TestSecurity extends SecurityConfig {
        @Override @Bean public JwtDecoder jwtDecoder() {
            return token -> {
                if (!List.of("cliente","administrador").contains(token)) throw new BadJwtException("Token de prueba invalido");
                var jwt = Jwt.withTokenValue(token).header("alg","RS256").subject("test");
                return token.equals("cliente")
                    ? jwt.claim("iss","https://cognito.example").claim("cognito:groups",List.of("Cliente")).build()
                    : jwt.claim("iss","https://azure.example").claim("roles",List.of("Administrador")).build();
            };
        }
    }
    @RestController static class Probe {
        @GetMapping("/prueba-protegida") String protegida() {return "ok";}
    }
    @BeforeAll static void start() {
        context=SpringApplication.run(App.class,
            "--spring.config.location=optional:classpath:/security-isolated.properties",
            "--server.address=127.0.0.1","--server.port=0",
            "--spring.main.banner-mode=off",
            "--spring.security.oauth2.resourceserver.jwt.tenant-id=test",
            "--app.seguridad.azure-client-id=test","--app.seguridad.cognito-client-id=test",
            "--app.seguridad.cognito-issuer=https://cognito.example",
            "--app.pago.url=http://127.0.0.1:1",
            "--app.webpay.frontend-url=http://localhost:5173/pago/resultado");
        base="http://127.0.0.1:"+context.getEnvironment().getProperty("local.server.port");
    }
    @AfterAll static void stop() {if(context!=null) context.close();}
    int request(String method,String path,String token) throws Exception {
        var builder=HttpRequest.newBuilder(URI.create(base+path)).method(method,HttpRequest.BodyPublishers.noBody());
        if(token!=null) builder.header("Authorization","Bearer "+token);
        return HttpClient.newHttpClient().send(builder.build(),HttpResponse.BodyHandlers.discarding()).statusCode();
    }
    @Test void retornoGetSinParametros() throws Exception {assertEquals(400,request("GET","/api/v1/pagos/webpay/retorno",null));}
    @Test void retornoPostSinParametros() throws Exception {assertEquals(400,request("POST","/api/v1/pagos/webpay/retorno",null));}
    @Test void errorDirectoNoEsPublico() throws Exception {assertEquals(401,request("GET","/error",null));}
    @Test void rutasProtegidasExigenJwtYRol() throws Exception {
        assertEquals(403,request("POST","/api/v1/pagos","cliente"));
        assertEquals(401,request("GET","/prueba-protegida",null));
        assertEquals(401,request("GET","/prueba-protegida","invalido"));
        assertEquals(403,request("GET","/prueba-protegida","administrador"));
        assertEquals(200,request("GET","/prueba-protegida","cliente"));
        assertEquals(401,request("POST","/api/v1/pagos/webpay/transacciones",null));
    }
    @Test void soloAdministradorVeEventosYNoPuedeValidarCompras() throws Exception {
        var eventos="/api/v1/pagos/webpay/antifraude/eventos";
        assertEquals(401,request("GET",eventos,null));
        assertEquals(403,request("GET",eventos,"cliente"));
        assertEquals(403,request("POST","/api/v1/pagos/webpay/validar","administrador"));

        var peticion = HttpRequest.newBuilder(URI.create(base + eventos))
                .header("Authorization", "Bearer administrador").build();
        var respuesta = HttpClient.newHttpClient().send(peticion, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, respuesta.statusCode());
        var cuerpo = context.getBean(JsonMapper.class).readTree(respuesta.body());
        assertEquals(3, cuerpo.size());
        assertEquals("d2f6db111ff5", cuerpo.get(0).get("idCliente").asString());
        assertEquals("d2f6db111ff5", cuerpo.get(1).get("idCliente").asString());
        assertEquals("2362f9a77843", cuerpo.get(2).get("idCliente").asString());
        assertEquals("2026-12-16T12:00:00Z", cuerpo.get(0).get("fecha").asString());
        assertEquals("BLOQUEADO", cuerpo.get(0).get("resultado").asString());
        assertEquals(2, cuerpo.get(0).get("particion").intValue());
        assertEquals("9007199254740993", cuerpo.get(0).get("offset").asString());
        assertFalse(respuesta.body().contains("cognito:"));
        assertFalse(respuesta.body().contains(OTRO_USUARIO));
    }

    private static ResultSet filaEvento(String usuario, String offset) throws SQLException {
        var fila = mock(ResultSet.class);
        when(fila.getObject("procesada", LocalDateTime.class)).thenReturn(LocalDateTime.of(2026, 12, 16, 12, 0));
        when(fila.getString("resultado")).thenReturn("BLOQUEADO");
        when(fila.getInt("particion")).thenReturn(2);
        when(fila.getString("kafka_offset")).thenReturn(offset);
        when(fila.getString("usuario")).thenReturn(usuario);
        return fila;
    }
}
