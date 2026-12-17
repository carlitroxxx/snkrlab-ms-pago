package com.snkrlab.pago.webpay;

import com.snkrlab.pago.model.Pago;
import com.snkrlab.pago.repository.PagoRepository;
import com.snkrlab.pago.service.AntifraudeKafka;
import com.snkrlab.pago.service.ValidacionPagoService;
import java.sql.DriverManager;
import java.time.*;
import java.util.UUID;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.*;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.persistence.autoconfigure.EntityScan;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.*;
import org.springframework.core.io.*;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@EnabledIfEnvironmentVariable(named = "SNKRLAB_FASE4_ISOLATED", matches = "true")
class AntifraudeKafkaMySqlTest {
    private static final String DB = "jdbc:mysql://127.0.0.1:33364/snkrlab_fase4_test";
    private static final String ISSUER = "https://cognito.example";
    private static ConfigurableApplicationContext contexto;
    private static ValidacionPagoService validacion;
    private static Reloj reloj;
    private static JdbcTemplate db;

    static class Reloj extends Clock {
        volatile Instant ahora = Instant.parse("2026-12-16T12:00:00Z");
        public Instant instant() { return ahora; }
        public ZoneId getZone() { return ZoneOffset.UTC; }
        public Clock withZone(ZoneId zona) { return this; }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    @EntityScan(basePackageClasses = {Pago.class, WebpayIntento.class})
    @EnableJpaRepositories(basePackageClasses = {PagoRepository.class, WebpayRepository.class})
    @Import({ValidacionPagoService.class, AntifraudeKafka.class, UsuarioPagoGuard.class, CompraGuard.class, WebpayService.class})
    static class App {
        @Bean Reloj reloj() { return new Reloj(); }
        @Bean WebpayGateway gateway() { return mock(WebpayGateway.class); }
        @Bean OrdenConsultaClient ordenes() { return mock(OrdenConsultaClient.class); }
    }

    @BeforeAll static void iniciar() throws Exception {
        try (var conexion = DriverManager.getConnection(DB, "root", "");
             var consulta = conexion.createStatement();
             var filas = consulta.executeQuery("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE()")) {
            assertTrue(filas.next());
            if (filas.getInt(1) == 0) {
                ScriptUtils.executeSqlScript(conexion, new ClassPathResource("fase3-base.sql"));
                ScriptUtils.executeSqlScript(conexion, new FileSystemResource("docs/fase3-02-antifraude.sql"));
                ScriptUtils.executeSqlScript(conexion, new FileSystemResource("docs/fase4-01-antifraude-kafka.sql"));
            }
        }
        contexto = new SpringApplicationBuilderCompat().start();
        validacion = contexto.getBean(ValidacionPagoService.class);
        reloj = contexto.getBean(Reloj.class);
        db = contexto.getBean(JdbcTemplate.class);
    }

    private static class SpringApplicationBuilderCompat {
        ConfigurableApplicationContext start() {
            var app = new SpringApplication(App.class);
            app.setWebApplicationType(WebApplicationType.NONE);
            return app.run("--spring.datasource.url=" + DB, "--spring.datasource.username=root",
                "--spring.datasource.password=", "--spring.kafka.bootstrap-servers=127.0.0.1:39092",
                "--spring.kafka.consumer.group-id=snkrlab-fase4-pruebas",
                "--app.webpay.return-url=http://localhost/retorno", "--app.seguridad.cognito-issuer=" + ISSUER);
        }
    }

    @AfterAll static void cerrar() { if (contexto != null) contexto.close(); }

    private String usuario() { return "cognito:" + UUID.randomUUID(); }
    private UUID emitir(String usuario) { return validacion.solicitar(usuario, UUID.randomUUID()).id(); }
    private void avanzar(long ms) { reloj.ahora = reloj.ahora.plusMillis(ms); }
    private void esperar(java.util.function.BooleanSupplier listo) throws InterruptedException {
        long limite = System.nanoTime() + TimeUnit.SECONDS.toNanos(25);
        while (!listo.getAsBoolean() && System.nanoTime() < limite) Thread.sleep(60);
        assertTrue(listo.getAsBoolean(), "Kafka no procesó el registro a tiempo");
    }

    @Test void tercerIntentoBloqueaSinProlongarYElOtraCuentaContinua() throws Exception {
        var u = usuario();
        var primero = emitir(u);
        esperar(() -> "AUTORIZADO".equals(validacion.consultar(u, primero).estado()));
        avanzar(4000);
        emitir(u);
        avanzar(5999);
        var tercero = emitir(u);
        esperar(() -> "BLOQUEADO".equals(validacion.consultar(u, tercero).estado()));
        var claveRechazada = UUID.randomUUID();
        assertEquals(30, validacion.solicitar(u, claveRechazada).segundosRestantes());
        avanzar(5000);
        assertEquals(25, validacion.solicitar(u, UUID.randomUUID()).segundosRestantes());
        var otro = usuario();
        var ajeno = emitir(otro);
        esperar(() -> "AUTORIZADO".equals(validacion.consultar(otro, ajeno).estado()));
        avanzar(25000);
        assertEquals("NO_VIGENTE", validacion.solicitar(u, claveRechazada).estado());
        var nuevo = emitir(u);
        esperar(() -> "AUTORIZADO".equals(validacion.consultar(u, nuevo).estado()));
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM alertas_fraude WHERE usuario_id=?", Integer.class, u));
    }

    @Test void exactamenteDiezSegundosNoBloquea() throws Exception {
        var u = usuario();
        emitir(u);
        avanzar(5000);
        emitir(u);
        avanzar(5000);
        var ultimo = emitir(u);
        esperar(() -> "AUTORIZADO".equals(validacion.consultar(u, ultimo).estado()));
    }

    @Test void consultaBloqueoPorJwtSinRegistrarIntentosNiExtenderPlazo() throws Exception {
        String sujeto = UUID.randomUUID().toString();
        String u = "cognito:" + sujeto;
        var cliente = Jwt.withTokenValue("prueba").header("alg", "RS256").claim("iss", ISSUER)
                .subject(sujeto).claim("oid", UUID.randomUUID().toString()).build();
        var otro = Jwt.withTokenValue("prueba").header("alg", "RS256").claim("iss", ISSUER)
                .subject(UUID.randomUUID().toString()).claim("oid", sujeto).build();
        var controller = new ValidacionPagoController(validacion, contexto.getBean(WebpayService.class));

        emitir(u);
        emitir(u);
        emitir(u);
        esperar(() -> validacion.bloqueoRestante(u) == 30);
        var respuesta = controller.bloqueo(cliente);
        assertEquals(30, respuesta.getBody().segundosRestantes());
        assertEquals("no-store", respuesta.getHeaders().getCacheControl());
        assertEquals(0, controller.bloqueo(otro).getBody().segundosRestantes());
        var plazo = db.queryForObject("SELECT bloqueado_hasta FROM antifraude_bloqueo WHERE usuario=?",
                LocalDateTime.class, u);

        avanzar(29001);
        assertEquals(1, controller.bloqueo(cliente).getBody().segundosRestantes());
        avanzar(999);
        assertEquals(0, controller.bloqueo(cliente).getBody().segundosRestantes());
        assertEquals(plazo, db.queryForObject("SELECT bloqueado_hasta FROM antifraude_bloqueo WHERE usuario=?",
                LocalDateTime.class, u));
        assertEquals(3, db.queryForObject("SELECT COUNT(*) FROM antifraude_solicitud WHERE usuario=?",
                Integer.class, u));
        assertEquals(3, db.queryForObject("SELECT COUNT(*) FROM antifraude_evento WHERE usuario=?",
                Integer.class, u));
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM alertas_fraude WHERE usuario_id=?",
                Integer.class, u));
    }

    @Test void retrasoConcurrenciaYRedeliveryNoAutorizanNiDuplican() throws Exception {
        var u = usuario();
        var container = contexto.getBean(KafkaListenerEndpointRegistry.class).getListenerContainer("intentosPago");
        assertNotNull(container);
        container.stop();
        var clave = UUID.randomUUID();
        UUID id;
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var tareas = java.util.stream.IntStream.range(0, 8)
                .mapToObj(i -> (Callable<UUID>) () -> validacion.solicitar(u, clave).id()).toList();
            var resultados = pool.invokeAll(tareas);
            id = resultados.getFirst().get();
            for (var resultado : resultados) assertEquals(id, resultado.get());
            assertEquals("PENDIENTE", validacion.consultar(u, id).estado());
            assertEquals(412, assertThrows(ResponseStatusException.class,
                () -> validacion.vincular(u, id, UUID.randomUUID())).getStatusCode().value());
        } finally { container.start(); }
        esperar(() -> "AUTORIZADO".equals(validacion.consultar(u, id).estado()));
        @SuppressWarnings("unchecked")
        var kafka = (KafkaTemplate<String,String>) contexto.getBean(KafkaTemplate.class);
        kafka.send(ValidacionPagoService.TOPICO, u, id.toString()).get(10, TimeUnit.SECONDS);
        // Un evento posterior del mismo usuario cruza la misma partición y confirma el avance.
        var posterior = emitir(u);
        esperar(() -> "AUTORIZADO".equals(validacion.consultar(u, posterior).estado()));
        assertEquals(2, db.queryForObject("SELECT COUNT(*) FROM antifraude_evento WHERE usuario=?", Integer.class, u));
        assertThrows(ResponseStatusException.class, () -> validacion.vincular(u, id, UUID.randomUUID()));
    }

    @Test void permisoVencidoAjenoOConsumidoNoCreaOtroPagoYLaRecuperacionEsIdempotente() throws Exception {
        var u = usuario();
        var jwt = Jwt.withTokenValue("prueba").header("alg","RS256").claim("iss",ISSUER).subject(u.substring(8)).build();
        var servicio = contexto.getBean(WebpayService.class);
        var gateway = contexto.getBean(WebpayGateway.class);
        var ordenes = contexto.getBean(OrdenConsultaClient.class);
        clearInvocations(gateway);
        var checkout = UUID.randomUUID();
        long orden = java.util.concurrent.ThreadLocalRandom.current().nextLong(10000, Long.MAX_VALUE);
        when(ordenes.consultar(orden, jwt)).thenReturn(new OrdenConsultaClient.Orden(orden,checkout,u,1000,"CLP","PENDIENTE_PAGO"));
        var vencido = emitir(u);
        esperar(() -> "AUTORIZADO".equals(validacion.consultar(u, vencido).estado()));
        avanzar(60000);
        assertThrows(ResponseStatusException.class, () -> validacion.vincular(u,vencido,checkout));
        var permiso = emitir(u);
        esperar(() -> "AUTORIZADO".equals(validacion.consultar(u, permiso).estado()));
        assertThrows(ResponseStatusException.class, () -> validacion.vincular(usuario(),permiso,checkout));
        var intento = UUID.randomUUID();
        assertEquals(412, assertThrows(ResponseStatusException.class,
            () -> servicio.crear(new WebpayService.Solicitud(intento,checkout,orden,null),jwt)).getStatusCode().value());
        verifyNoInteractions(gateway);
        validacion.vincular(u,permiso,checkout);
        assertThrows(ResponseStatusException.class, () -> validacion.vincular(u,permiso,UUID.randomUUID()));
        when(gateway.crear(anyString(),anyString(),eq(1000),anyString()))
            .thenReturn(new WebpayGateway.Creada(UUID.randomUUID().toString(),"https://example.test"));
        var solicitud = new WebpayService.Solicitud(intento,checkout,orden,permiso);
        assertEquals("PENDIENTE",servicio.crear(solicitud,jwt).estado());
        assertNull(servicio.crear(new WebpayService.Solicitud(intento,checkout,orden),jwt).token());
        assertThrows(ResponseStatusException.class, () -> validacion.vincular(u,permiso,checkout));
        verify(gateway,times(1)).crear(anyString(),anyString(),eq(1000),anyString());
        verify(gateway,never()).confirmar(any());
    }
}
