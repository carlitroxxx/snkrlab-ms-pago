package com.snkrlab.pago.webpay;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.snkrlab.pago.config.SecurityConfig;
import com.snkrlab.pago.model.Pago;
import com.snkrlab.pago.repository.PagoRepository;
import com.snkrlab.pago.service.ValidacionPagoService;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.sql.DriverManager;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.*;
import org.slf4j.LoggerFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.persistence.autoconfigure.EntityScan;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.*;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Dos servidores HTTP reales; MySQL aislado ya preparado; SDK y consulta de Ordenes son dobles.
 * Verifica normalizacion, correlacion, idempotencia y diagnostico sin valores sensibles.
 * Compilar primero el checkout vecino de Carrito con scripts/probar-retorno-http.ps1.
 */
@EnabledIfEnvironmentVariable(named="SNKRLAB_MYSQL_TEST_URL", matches=".+")
class RetornoWebpayHttpMySqlTest {
    static final String RUTA_CARRITO="/api/v1/carrito/webpay/retorno";
    static final String RUTA_PAGO="/api/v1/pagos/webpay/retorno";
    static final String FRONTEND="http://localhost:5173/pago/resultado";
    static final String LOGGER_CARRITO="com.snkrlab.carrito.controller.WebpayRetornoController";
    static final AtomicLong SECUENCIA=new AtomicLong(System.currentTimeMillis());
    static ConfigurableApplicationContext pagoContext,carritoContext;
    static URLClassLoader carritoLoader;
    static WebpayRepository repo;
    static WebpayGateway gateway;
    static JdbcTemplate jdbc;
    static String pagoUrl,carritoUrl;
    static HttpClient http;
    static Logger pagoLogger,carritoLogger;
    static ListAppender<ILoggingEvent> pagoLogs,carritoLogs;
    final List<String> valoresPrivados=new ArrayList<>();

    @Configuration(proxyBeanMethods=false)
    @EnableAutoConfiguration
    @EntityScan(basePackageClasses={Pago.class,WebpayIntento.class})
    @EnableJpaRepositories(basePackageClasses={PagoRepository.class,WebpayRepository.class})
    @Import({WebpayController.class,WebpayService.class,CompraGuard.class,UsuarioPagoGuard.class,
        ValidacionPagoService.class,SeguridadPago.class})
    static class PagoApp {
        @Bean WebpayGateway gateway() {return mock(WebpayGateway.class);}
        @Bean OrdenConsultaClient ordenes() {return mock(OrdenConsultaClient.class);}
        @Bean Clock reloj() {return Clock.fixed(Instant.parse("2026-12-09T12:00:00Z"),ZoneOffset.UTC);}
    }
    @Configuration
    static class SeguridadPago extends SecurityConfig {
        @Override @Bean public JwtDecoder jwtDecoder() {
            return token -> {
                if(!token.startsWith("prueba-retorno-")) throw new BadJwtException("JWT de prueba invalido");
                return Jwt.withTokenValue(token).header("alg","RS256").subject(token)
                    .claim("iss","https://cognito.example").claim("cognito:groups",List.of("Cliente")).build();
            };
        }
    }
    @Configuration(proxyBeanMethods=false)
    @EnableAutoConfiguration(excludeName="org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration")
    static class CarritoApp {}

    static String[] argumentos(String... extras) {
        var args=new ArrayList<>(List.of(
            "--spring.config.location=optional:classpath:/retorno-http-aislado.properties",
            "--server.address=127.0.0.1","--server.port=0","--spring.main.banner-mode=off",
            "--spring.security.oauth2.resourceserver.jwt.tenant-id=test",
            "--app.seguridad.azure-client-id=test","--app.seguridad.cognito-client-id=test",
            "--app.seguridad.cognito-issuer=https://cognito.example",
            "--app.webpay.frontend-url="+FRONTEND,"--WEBPAY_FRONTEND_URL="+FRONTEND,
            "--logging.level.root=WARN","--logging.level."+LOGGER_CARRITO+"=INFO",
            "--logging.level.com.snkrlab.pago.webpay.WebpayController=INFO"));
        args.addAll(List.of(extras)); return args.toArray(String[]::new);
    }
    @BeforeAll static void iniciar() throws Exception {
        String url=System.getenv("SNKRLAB_MYSQL_TEST_URL");
        assertTrue(url.matches("jdbc:mysql://127\\.0\\.0\\.1:[0-9]+/snkrlab_fase3_test(\\?.*)?"),
            "Solo se admite la base local aislada snkrlab_fase3_test");
        // No crea ni migra tablas. Reutiliza el esquema aislado validado en fase 3.
        try(var conexion=DriverManager.getConnection(url,"root",""); var statement=conexion.createStatement()) {
            try(var rows=statement.executeQuery("SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='webpay_intentos' AND column_name='fecha_inicio'")) {
                rows.next(); assertEquals(1,rows.getInt(1),"El esquema aislado de fase 3 debe estar preparado");
            }
            try(var rows=statement.executeQuery("SELECT COUNT(*) FROM webpay_intentos WHERE orden_id IN (29,45,47)")) {
                rows.next(); assertEquals(0,rows.getInt(1),"No se permiten operaciones reales en esta base de pruebas");
            }
        }
        pagoContext=SpringApplication.run(PagoApp.class,argumentos(
            "--spring.datasource.url="+url,"--spring.datasource.username=root","--spring.datasource.password=",
            "--spring.jpa.hibernate.ddl-auto=validate","--spring.jpa.open-in-view=false",
            "--spring.jpa.show-sql=false","--app.webpay.return-url=http://localhost/retorno"));
        repo=pagoContext.getBean(WebpayRepository.class); gateway=pagoContext.getBean(WebpayGateway.class);
        jdbc=pagoContext.getBean(JdbcTemplate.class);
        pagoUrl="http://127.0.0.1:"+pagoContext.getEnvironment().getProperty("local.server.port");

        Path clasesCarrito=Path.of(System.getProperty("snkrlab.carrito.classes","../snkrlab-ms-carrito/target/classes")).toAbsolutePath().normalize();
        assertTrue(Files.isRegularFile(clasesCarrito.resolve("com/snkrlab/carrito/controller/WebpayRetornoController.class")),
            "Compilar Carrito antes de esta suite; no se sustituye su controlador por una copia o mock");
        carritoLoader=new URLClassLoader(new URL[]{clasesCarrito.toUri().toURL()},RetornoWebpayHttpMySqlTest.class.getClassLoader());
        Class<?> controller=Class.forName(LOGGER_CARRITO,true,carritoLoader);
        Class<?> security=Class.forName("com.snkrlab.carrito.config.SecurityConfig",true,carritoLoader);
        var app=new SpringApplication(new DefaultResourceLoader(carritoLoader),CarritoApp.class,controller,security);
        carritoContext=app.run(argumentos("--app.pago.url="+pagoUrl));
        carritoUrl="http://127.0.0.1:"+carritoContext.getEnvironment().getProperty("local.server.port");
        http=HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).connectTimeout(Duration.ofSeconds(5)).build();
        pagoLogger=(Logger)LoggerFactory.getLogger(WebpayController.class);
        carritoLogger=(Logger)LoggerFactory.getLogger(LOGGER_CARRITO);
        pagoLogs=new ListAppender<>(); pagoLogs.start(); pagoLogger.addAppender(pagoLogs);
        carritoLogs=new ListAppender<>(); carritoLogs.start(); carritoLogger.addAppender(carritoLogs);
    }
    @AfterAll static void cerrar() throws Exception {
        if(carritoLogger!=null) carritoLogger.detachAppender(carritoLogs);
        if(pagoLogger!=null) pagoLogger.detachAppender(pagoLogs);
        if(http!=null) http.close();
        if(carritoContext!=null) carritoContext.close();
        if(pagoContext!=null) pagoContext.close();
        if(carritoLoader!=null) carritoLoader.close();
    }
    @BeforeEach void preparar() {reset(gateway); pagoLogs.list.clear(); carritoLogs.list.clear();}
    @AfterEach void verificarPrivacidad() throws Exception {
        verify(gateway,never()).crear(anyString(),anyString(),anyInt(),anyString());
        for(var evento:Stream.concat(pagoLogs.list.stream(),carritoLogs.list.stream()).toList()) {
            assertNull(evento.getThrowableProxy(),"No se deben adjuntar excepciones al diagnostico");
            for(String valor:valoresPrivados)
                assertFalse(evento.getFormattedMessage().contains(valor),"El diagnostico debe omitir todos los valores");
        }
    }
    WebpayIntento intento() {
        var w=new WebpayIntento(); w.ordenId=SECUENCIA.incrementAndGet();
        w.checkoutId=UUID.randomUUID(); w.intentoId=UUID.randomUUID();
        w.usuarioId="cognito:prueba-retorno-"+UUID.randomUUID(); w.importe=1000;
        w.buyOrder="R"+UUID.randomUUID().toString().replace("-","").substring(0,25);
        w.sessionId=w.checkoutId.toString(); w.token=UUID.randomUUID().toString().replace("-","")+UUID.randomUUID().toString().replace("-","");
        w.estado="PENDIENTE"; w.fechaInicio=LocalDateTime.of(2026,12,9,12,0);
        valoresPrivados.addAll(List.of(w.usuarioId,w.buyOrder,w.sessionId,w.token));
        return repo.saveAndFlush(w);
    }
    MultiValueMap<String,String> normal(WebpayIntento w) {
        var params=new LinkedMultiValueMap<String,String>(); params.add("token_ws",w.token); return params;
    }
    MultiValueMap<String,String> anulacion(WebpayIntento w) {
        var params=new LinkedMultiValueMap<String,String>(); params.add("TBK_TOKEN",w.token);
        params.add("TBK_ORDEN_COMPRA",w.buyOrder); params.add("TBK_ID_SESION",w.sessionId); return params;
    }
    String formulario(MultiValueMap<String,String> params) {
        return params.entrySet().stream().flatMap(e -> e.getValue().stream().map(v ->
            URLEncoder.encode(e.getKey(),StandardCharsets.UTF_8)+"="+URLEncoder.encode(v,StandardCharsets.UTF_8)))
            .collect(java.util.stream.Collectors.joining("&"));
    }
    HttpResponse<String> enviar(String base,String ruta,String metodo,MultiValueMap<String,String> params) throws Exception {
        String body=formulario(params);
        var req=HttpRequest.newBuilder(URI.create(base+ruta+(metodo.equals("GET") && !body.isEmpty()?"?"+body:"")))
            .timeout(Duration.ofSeconds(15));
        if(metodo.equals("POST")) req.header("Content-Type","application/x-www-form-urlencoded; charset=UTF-8").POST(HttpRequest.BodyPublishers.ofString(body));
        else req.GET();
        return http.send(req.build(),HttpResponse.BodyHandlers.ofString());
    }
    HttpResponse<String> retornar(String metodo,MultiValueMap<String,String> params) throws Exception {
        return enviar(carritoUrl,RUTA_CARRITO,metodo,params);
    }
    HttpResponse<String> retornar(boolean directo,String metodo,MultiValueMap<String,String> params) throws Exception {
        return directo ? enviar(pagoUrl,RUTA_PAGO,metodo,params) : retornar(metodo,params);
    }
    WebpayGateway.Resultado resultado(WebpayIntento w,String estado,int codigo) {
        return new WebpayGateway.Resultado(w.buyOrder,w.sessionId,w.importe,estado,codigo);
    }
    void verificarEstado(WebpayIntento w,String estado,Boolean anulacion,boolean commit,int pagos) {
        var guardado=repo.findById(w.ordenId).orElseThrow();
        assertEquals(estado,guardado.estado); assertEquals(anulacion,guardado.anulacionRecibida);
        assertEquals(commit,guardado.commitIniciado);
        assertEquals(pagos,jdbc.queryForObject("SELECT COUNT(*) FROM pagos WHERE orden_id=?",Integer.class,w.ordenId));
        if(pagos==0) assertNull(guardado.pagoId); else assertNotNull(guardado.pagoId);
    }
    void verificar303(HttpResponse<String> response) {
        assertEquals(303,response.statusCode()); assertEquals(FRONTEND,response.headers().firstValue("Location").orElseThrow());
        assertEquals("no-store",response.headers().firstValue("Cache-Control").orElseThrow());
        assertEquals("no-referrer",response.headers().firstValue("Referrer-Policy").orElseThrow());
    }
    void motivo(ListAppender<ILoggingEvent> logs,String codigo) {
        assertTrue(logs.list.stream().anyMatch(e -> e.getFormattedMessage().contains("motivo="+codigo)),"Debe registrarse la causa especifica");
    }

    @ParameterizedTest @CsvSource({"GET,AUTHORIZED,0,APROBADO","POST,AUTHORIZED,0,APROBADO","GET,FAILED,-1,RECHAZADO","POST,FAILED,-1,RECHAZADO"})
    void retornoNormalConfirmaUnaVez(String metodo,String remoto,int codigo,String esperado) throws Exception {
        var w=intento(); when(gateway.confirmar(w.token)).thenReturn(resultado(w,remoto,codigo));
        verificar303(retornar(metodo,normal(w))); verificar303(retornar(metodo,normal(w)));
        verificarEstado(w,esperado,null,true,1);
        verify(gateway,times(1)).confirmar(w.token); verify(gateway,never()).consultar(any());
        assertTrue(pagoLogs.list.stream().anyMatch(e -> e.getFormattedMessage().contains("metodo=POST content_type=application/x-www-form-urlencoded")));
    }
    @ParameterizedTest @ValueSource(strings={"GET","POST"})
    void anulacionCompletaPersisteYNoConfirmaNiDuplica(String metodo) throws Exception {
        var w=intento(); when(gateway.consultar(w.token)).thenReturn(resultado(w,"INITIALIZED",0));
        verificar303(retornar(metodo,anulacion(w))); verificar303(retornar(metodo,anulacion(w)));
        verificar303(retornar("GET",normal(w)));
        verificarEstado(w,"ANULADO",true,false,1);
        verify(gateway,times(1)).consultar(w.token); verify(gateway,never()).confirmar(any());
    }
    static Stream<Arguments> camposPorMetodo() {
        return Stream.of("GET","POST").flatMap(m -> Stream.of("token_ws","TBK_TOKEN","TBK_ORDEN_COMPRA","TBK_ID_SESION").map(c -> Arguments.of(m,c)));
    }
    static Stream<Arguments> opcionalesVacios() {
        return Stream.of("GET","POST").flatMap(m ->
            Stream.of("token_ws","TBK_TOKEN","TBK_ORDEN_COMPRA","TBK_ID_SESION").flatMap(c ->
                Stream.of("","   ").flatMap(v -> Stream.of(false,true).map(d -> Arguments.of(m,c,v,d)))));
    }
    @ParameterizedTest @MethodSource("opcionalesVacios")
    void opcionalesVaciosNoCambianElFlujoNiDuplicanPagos(String metodo,String campo,String vacio,boolean directo) throws Exception {
        var w=intento(); boolean abortado=campo.equals("token_ws");
        var params=abortado?anulacion(w):normal(w); params.add(campo,vacio);
        when(gateway.consultar(w.token)).thenReturn(resultado(w,"INITIALIZED",0));
        when(gateway.confirmar(w.token)).thenReturn(resultado(w,"AUTHORIZED",0));
        verificar303(retornar(directo,metodo,params)); verificar303(retornar(directo,metodo,params));
        // Un retorno normal posterior tampoco confirma una anulacion ya persistida.
        verificar303(retornar(directo,"GET",normal(w)));
        verificarEstado(w,abortado?"ANULADO":"APROBADO",abortado?Boolean.TRUE:null,!abortado,1);
        if(abortado) {
            verify(gateway,times(1)).consultar(w.token); verify(gateway,never()).confirmar(any());
        } else {
            verify(gateway,times(1)).confirmar(w.token); verify(gateway,never()).consultar(any());
        }
    }
    @ParameterizedTest @MethodSource("camposPorMetodo")
    void duplicadosSeRechazanAntesDePago(String metodo,String campo) throws Exception {
        var w=intento(); var params=campo.equals("token_ws")?normal(w):anulacion(w);
        params.add(campo,params.getFirst(campo));
        assertEquals(400,retornar(metodo,params).statusCode());
        motivo(carritoLogs,"PARAMETRO_DUPLICADO_O_SIN_VALOR:"+campo);
        assertTrue(carritoLogs.list.stream().anyMatch(e -> e.getFormattedMessage().contains("duplicado=true")));
        assertTrue(pagoLogs.list.isEmpty()); verificarEstado(w,"PENDIENTE",null,false,0); verifyNoInteractions(gateway);
    }
    @ParameterizedTest @MethodSource("camposPorMetodo")
    void duplicadosConVaciosSeRechazanEnAmbosControladores(String metodo,String campo) throws Exception {
        var w=intento(); var base=campo.equals("token_ws")?normal(w):anulacion(w);
        String valor=base.getFirst(campo);
        for(var valores:List.of(List.of("",valor),List.of(valor,""),List.of("",""))) {
            var params=new LinkedMultiValueMap<String,String>(base); params.put(campo,valores);
            for(boolean directo:List.of(false,true)) {
                assertEquals(400,retornar(directo,metodo,params).statusCode());
                motivo(directo?pagoLogs:carritoLogs,"PARAMETRO_DUPLICADO_O_SIN_VALOR:"+campo);
            }
        }
        verificarEstado(w,"PENDIENTE",null,false,0); verifyNoInteractions(gateway);
    }
    static Stream<Arguments> correlacionAusente() {
        return Stream.of("GET","POST").flatMap(m -> Stream.of("TBK_ORDEN_COMPRA","TBK_ID_SESION","AMBOS").map(c -> Arguments.of(m,c)));
    }
    @ParameterizedTest @MethodSource("correlacionAusente")
    void anulacionSinObligatoriosSeRechazaEnPago(String metodo,String campo) throws Exception {
        var w=intento(); var params=anulacion(w);
        if(campo.equals("AMBOS")){params.remove("TBK_ORDEN_COMPRA");params.remove("TBK_ID_SESION");} else params.remove(campo);
        assertEquals(400,retornar(metodo,params).statusCode());
        motivo(pagoLogs,"ANULACION_SIN_CORRELACION_COMPLETA"); motivo(carritoLogs,"PAGO_RECHAZO_RETORNO");
        verificarEstado(w,"PENDIENTE",null,false,0); verifyNoInteractions(gateway);
    }
    @ParameterizedTest @MethodSource("correlacionAusente")
    void obligatoriosVaciosNoSeConfundenConOpcionales(String metodo,String campo) throws Exception {
        var w=intento();
        for(String vacio:List.of("","   ")) {
            var params=anulacion(w); params.add("token_ws","");
            if(campo.equals("AMBOS")){params.set("TBK_ORDEN_COMPRA",vacio);params.set("TBK_ID_SESION",vacio);}
            else params.set(campo,vacio);
            for(boolean directo:List.of(false,true)) {
                assertEquals(400,retornar(directo,metodo,params).statusCode());
                motivo(pagoLogs,"ANULACION_SIN_CORRELACION_COMPLETA");
            }
        }
        verificarEstado(w,"PENDIENTE",null,false,0); verifyNoInteractions(gateway);
    }
    @ParameterizedTest @CsvSource({"GET,TBK_ORDEN_COMPRA","POST,TBK_ORDEN_COMPRA","GET,TBK_ID_SESION","POST,TBK_ID_SESION"})
    void correlacionIncorrectaNoMarcaAnulacion(String metodo,String campo) throws Exception {
        var w=intento(); var params=anulacion(w); String ajeno="dato-ajeno-"+UUID.randomUUID(); valoresPrivados.add(ajeno); params.set(campo,ajeno);
        assertEquals(400,retornar(metodo,params).statusCode()); motivo(pagoLogs,"ANULACION_NO_CORRELACIONADA");
        verificarEstado(w,"PENDIENTE",null,false,0); verifyNoInteractions(gateway);
    }
    @ParameterizedTest @CsvSource({"GET,token_ws,TOKEN_NORMAL_DESCONOCIDO","POST,token_ws,TOKEN_NORMAL_DESCONOCIDO","GET,TBK_TOKEN,TOKEN_ANULACION_DESCONOCIDO","POST,TBK_TOKEN,TOKEN_ANULACION_DESCONOCIDO"})
    void tokenDesconocidoSeDiagnostica(String metodo,String campo,String esperado) throws Exception {
        var params=new LinkedMultiValueMap<String,String>(); String ajeno="token-ajeno-"+UUID.randomUUID(); valoresPrivados.add(ajeno); params.add(campo,ajeno);
        assertEquals(400,retornar(metodo,params).statusCode()); motivo(pagoLogs,esperado); verifyNoInteractions(gateway);
    }
    @ParameterizedTest @ValueSource(strings={"GET","POST"})
    void retornoSinParametrosSeDiagnosticaEnCadaControlador(String metodo) throws Exception {
        var vacio=new LinkedMultiValueMap<String,String>();
        assertEquals(400,retornar(metodo,vacio).statusCode()); motivo(carritoLogs,"SIN_PARAMETROS_RECONOCIDOS");
        assertEquals(400,enviar(pagoUrl,RUTA_PAGO,metodo,vacio).statusCode()); motivo(pagoLogs,"SIN_PARAMETROS_RECONOCIDOS");
        verifyNoInteractions(gateway);
    }
    @ParameterizedTest @ValueSource(strings={"GET","POST"})
    void timeoutCorrelacionadoSoloConsultaYPermaneceIncierto(String metodo) throws Exception {
        var w=intento(); var params=anulacion(w); params.remove("TBK_TOKEN");
        when(gateway.consultar(w.token)).thenReturn(resultado(w,"INITIALIZED",0));
        verificar303(retornar(metodo,params)); verificarEstado(w,"INCIERTO",null,false,0);
        verify(gateway).consultar(w.token); verify(gateway,never()).confirmar(any());
    }
    @ParameterizedTest @ValueSource(strings={"GET","POST"})
    void retornoMixtoSoloConsulta(String metodo) throws Exception {
        var w=intento(); var params=anulacion(w); params.add("token_ws",w.token);
        when(gateway.consultar(w.token)).thenReturn(resultado(w,"INITIALIZED",0));
        verificar303(retornar(metodo,params)); verificarEstado(w,"INCIERTO",null,false,0);
        verify(gateway).consultar(w.token); verify(gateway,never()).confirmar(any());
    }
    @ParameterizedTest @CsvSource({"GET,TBK_ORDEN_COMPRA","POST,TBK_ORDEN_COMPRA","GET,TBK_ID_SESION","POST,TBK_ID_SESION"})
    void retornoMixtoExigeCorrelacionCompletaYCorrecta(String metodo,String campo) throws Exception {
        var w=intento();
        for(String valor:List.of("","otra-correlacion")) {
            var params=anulacion(w); params.add("token_ws",w.token); params.set(campo,valor);
            for(boolean directo:List.of(false,true)) {
                assertEquals(400,retornar(directo,metodo,params).statusCode());
                motivo(pagoLogs,valor.isEmpty()?"ANULACION_SIN_CORRELACION_COMPLETA":"ANULACION_NO_CORRELACIONADA");
            }
        }
        verificarEstado(w,"PENDIENTE",null,false,0); verifyNoInteractions(gateway);
    }
    @ParameterizedTest @MethodSource("camposPorMetodo")
    void excesoDeLongitudYBlancosSeDiagnostican(String metodo,String campo) throws Exception {
        var params=new LinkedMultiValueMap<String,String>();
        for(boolean directo:List.of(false,true)) {
            for(String valor:List.of("x".repeat(129)," ".repeat(129))) {
                params.set(campo,valor); assertEquals(400,retornar(directo,metodo,params).statusCode());
                motivo(directo?pagoLogs:carritoLogs,"PARAMETRO_DEMASIADO_LARGO:"+campo);
            }
            params.set(campo,"   "); assertEquals(400,retornar(directo,metodo,params).statusCode());
            motivo(directo?pagoLogs:carritoLogs,"SIN_PARAMETROS_RECONOCIDOS");
        }
        verifyNoInteractions(gateway);
    }
    @Test void jsonNoSeInterpretaComoFormularioNiSeRegistraSuContenido() throws Exception {
        String valor="contenido-privado-"+UUID.randomUUID(); valoresPrivados.add(valor);
        var req=HttpRequest.newBuilder(URI.create(carritoUrl+RUTA_CARRITO)).header("Content-Type","application/json")
            .POST(HttpRequest.BodyPublishers.ofString("{\"TBK_TOKEN\":\""+valor+"\"}")).build();
        assertEquals(400,http.send(req,HttpResponse.BodyHandlers.ofString()).statusCode()); motivo(carritoLogs,"SIN_PARAMETROS_RECONOCIDOS");
        assertTrue(carritoLogs.list.stream().anyMatch(e -> e.getFormattedMessage().contains("content_type=application/json")));
        verifyNoInteractions(gateway);
    }
    @Test void parametrosDesconocidosYCabecerasNoFiltranValores() throws Exception {
        var w=intento(); when(gateway.consultar(w.token)).thenReturn(resultado(w,"INITIALIZED",0));
        String privado="privado-"+UUID.randomUUID(); valoresPrivados.add(privado);
        var params=anulacion(w); params.add(privado,privado); params.add("credencial",privado);
        var req=HttpRequest.newBuilder(URI.create(carritoUrl+RUTA_CARRITO))
            .header("Content-Type","application/x-www-form-urlencoded; dato="+privado).header("Cookie","secreto="+privado)
            .POST(HttpRequest.BodyPublishers.ofString(formulario(params))).build();
        verificar303(http.send(req,HttpResponse.BodyHandlers.ofString())); verificarEstado(w,"ANULADO",true,false,1);
    }
    @Test void pagoDirectoRegistraVacioOriginalPeroProcesaAnulacion() throws Exception {
        var w=intento(); when(gateway.consultar(w.token)).thenReturn(resultado(w,"INITIALIZED",0));
        var params=anulacion(w); params.add("token_ws","");
        verificar303(enviar(pagoUrl,RUTA_PAGO,"POST",params));
        verificarEstado(w,"ANULADO",true,false,1); verify(gateway,never()).confirmar(any());
        assertTrue(pagoLogs.list.stream().anyMatch(e -> e.getFormattedMessage().contains("token_ws={presente=true,cantidad=1,duplicado=false,vacios=1,longitudes=[0]}")));
    }
    @Test void tokenAnulacionVacioNoDesplazaTokenNormal() throws Exception {
        var w=intento(); var params=normal(w); params.add("TBK_TOKEN","");
        when(gateway.confirmar(w.token)).thenReturn(resultado(w,"AUTHORIZED",0));
        verificar303(enviar(pagoUrl,RUTA_PAGO,"POST",params)); verificarEstado(w,"APROBADO",null,true,1);
        verify(gateway,times(1)).confirmar(w.token); verify(gateway,never()).consultar(any());
    }
    @ParameterizedTest @MethodSource("camposPorMetodo")
    void pagoDirectoRechazaDuplicadosAntesDeReducirElMapa(String metodo,String campo) throws Exception {
        var w=intento(); var params=campo.equals("token_ws")?normal(w):anulacion(w); params.add(campo,"duplicado-ajeno");
        assertEquals(400,enviar(pagoUrl,RUTA_PAGO,metodo,params).statusCode());
        motivo(pagoLogs,"PARAMETRO_DUPLICADO_O_SIN_VALOR:"+campo);
        verificarEstado(w,"PENDIENTE",null,false,0); verifyNoInteractions(gateway);
        assertTrue(pagoLogs.list.stream().anyMatch(e -> e.getFormattedMessage().contains("duplicado=true")));
    }
    @Test void falloDeStatusConservaAnulacionYSeRecuperaSinCommit() throws Exception {
        var w=intento(); when(gateway.consultar(w.token)).thenThrow(new java.io.IOException("fallo sintetico"));
        verificar303(retornar("POST",anulacion(w))); verificarEstado(w,"INCIERTO",true,false,0);
        doReturn(resultado(w,"INITIALIZED",0)).when(gateway).consultar(w.token);
        var req=HttpRequest.newBuilder(URI.create(pagoUrl+"/api/v1/pagos/webpay/ordenes/"+w.ordenId+"/sincronizacion"))
            .header("Authorization","Bearer "+w.usuarioId.substring("cognito:".length())).POST(HttpRequest.BodyPublishers.noBody()).build();
        assertEquals(200,http.send(req,HttpResponse.BodyHandlers.ofString()).statusCode());
        verificarEstado(w,"ANULADO",true,false,1);
        verify(gateway,times(2)).consultar(w.token); verify(gateway,never()).confirmar(any());
    }
    @ParameterizedTest @ValueSource(strings={"orden","sesion","importe"})
    void respuestaSdkNoCorrelacionadaPermaneceIncierta(String campo) throws Exception {
        var w=intento(); when(gateway.consultar(w.token)).thenReturn(new WebpayGateway.Resultado(
            campo.equals("orden")?"otra":w.buyOrder,campo.equals("sesion")?"otra":w.sessionId,campo.equals("importe")?1:w.importe,"INITIALIZED",0));
        verificar303(retornar("POST",anulacion(w))); verificarEstado(w,"INCIERTO",true,false,0);
        verify(gateway,never()).confirmar(any());
    }
    @Test void correlacionSinTokenDesconocidaSeDiagnostica() throws Exception {
        var params=new LinkedMultiValueMap<String,String>(); params.add("TBK_ORDEN_COMPRA","orden-inexistente"); params.add("TBK_ID_SESION","sesion-inexistente");
        assertEquals(400,retornar("POST",params).statusCode()); motivo(pagoLogs,"CORRELACION_DESCONOCIDA"); verifyNoInteractions(gateway);
    }
}
