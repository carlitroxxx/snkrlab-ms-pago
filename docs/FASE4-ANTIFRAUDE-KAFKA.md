# Antifraude de Webpay mediante Kafka

Pago recibe `POST /api/v1/pagos/webpay/validar` con una clave UUID por clic. El usuario se deriva del JWT validado. El outbox es `antifraude_solicitud`. El emisor publica solo el ID de validación en `intentos_pago`, con el usuario canónico como clave de partición. El consumidor verifica esa correlación contra MySQL antes de registrar `antifraude_evento`. La misma transacción guarda el bloqueo y la alerta cuando corresponde. El offset se confirma después de MySQL. Una redelivery conserva la primera coordenada del evento y no vuelve a contar el clic.

La ventana cubre `(t − 10 s, t]`, con hora UTC de admisión en Pago. El tercer intento bloquea durante 30 segundos desde su procesamiento. Los clics rechazados por bloqueo vigente conservan su clave de idempotencia sin producir otro evento. El consumidor también descarta del cómputo las solicitudes ya en cola detrás de la que activó el bloqueo. El bloqueo vence por fecha, sin un trabajo programado de desbloqueo.

Un permiso favorable vale hasta 60 segundos desde la admisión, corresponde a la última validación del usuario y requiere que las anteriores estén procesadas. Carrito vincula el permiso al UUID de checkout antes de crear su orden. Pago consume el permiso en la misma transacción que reserva la creación Webpay. La recuperación de una transacción previamente reservada usa sus identificadores originales. Las consultas, confirmaciones y retornos no publican intentos. Si la respuesta de inicio se pierde, Carrito conserva su reserva para conciliación.

## Preparación local y despliegue

Ejecutar los pasos de instalación únicamente en el ambiente autorizado. Esta fase no aplica cambios a bases operativas ni reconstruye servicios.

1. Pausar los nuevos inicios de compra. Tomar un respaldo de Pago y verificar que está aplicado el esquema de fase 3, incluido `pago_usuario_guard`. Ejecutar una vez [fase4-01-antifraude-kafka.sql](fase4-01-antifraude-kafka.sql) sobre la base correspondiente. Crea tres tablas InnoDB y deja los pagos, alertas e intentos anteriores en su sitio. El DDL de MySQL no tiene rollback transaccional conjunto. Hibernate conserva `ddl-auto: validate`.
2. Crear explícitamente el tópico. Desde la raíz del Compose local, con Kafka activo:

   ```powershell
   docker compose exec -T kafka kafka-topics --bootstrap-server kafka:29092 --create --if-not-exists --topic intentos_pago --partitions 3 --replication-factor 1
   docker compose exec -T kafka kafka-topics --bootstrap-server kafka:29092 --describe --topic intentos_pago
   ```

3. Pago usa `KAFKA_BOOTSTRAP_SERVERS=kafka:29092` en el Compose principal y `localhost:9092` si se arranca fuera de Docker. El grupo es `snkrlab-pago-antifraude-v1`. Fijar el número de particiones para conservar el orden por usuario. Para cambiarlo, planificar una transición con la publicación detenida y el grupo al día. Vigilar el atraso del grupo y la antigüedad de las solicitudes por publicar.
4. El frontend requiere `VITE_API_PAGO_URL=http://localhost:8087/api/v1/pagos` en desarrollo local para la vista administrativa. Ejemplo desde la carpeta frontend:

   ```powershell
   $env:VITE_API_PAGO_URL = 'http://localhost:8087/api/v1/pagos'
   npm run dev
   ```

   Para la imagen frontend, pasar la misma variable como argumento de compilación. En AWS usar la URL HTTPS del API de Pago accesible desde el navegador. La consulta de intentos es exclusiva del rol Administrador en el backend. Navegación y carrito mantienen su WebSocket habitual.
5. En AWS, usar el bootstrap privado anunciado por el broker, configurar conexión cifrada y autenticación conforme a ese broker, y limitar a Pago los permisos de escritura en el tópico y de lectura en su grupo. Adecuar réplica y retención a la topología disponible. Conservar las URL de Webpay del entorno. Desplegar Pago, Carrito y frontend como un solo cambio de contrato. No dejar réplicas del antifraude anterior aceptando nuevas compras en paralelo.
6. Para el retorno de Webpay, configurar `APPLICATION_CONFIG_PAGO_URL` en Carrito con la URL privada de Pago y `WEBPAY_RETURN_URL` en Pago con la URL HTTPS pública de `/api/v1/carrito/webpay/retorno`. En API Gateway, las rutas exactas GET y POST de ese retorno se sirven sin authorizer. Incluir el stage en la URL pública cuando corresponda. Definir `WEBPAY_FRONTEND_URL` en Carrito y Pago con la misma URL publicada de `/pago/resultado`, incluido el prefijo del frontend. El build de producción usa `/desarrollo/` por defecto. El hosting debe servir `index.html` en esa ruta.
7. Retirar la variable anterior `ANTIFRAUDE_MODO_DEMOSTRACION` y su overlay de las instrucciones de operación. Los scripts [revisión](fase3-01-revision.sql), [migración](fase3-02-antifraude.sql) y [verificación](fase3-03-verificacion.sql) acompañan la preparación del esquema de fase 3.

Después de aplicar la migración y preparar el tópico, la reconstrucción local del backend, si está autorizada, usa `docker compose up -d --no-deps --build ms-pago ms-carrito`. El frontend se reconstruye o inicia con su configuración habitual. Nunca probar la migración sobre la base operativa para verificar un ensayo.

## Ensayo manual por frontend

1. Abrir Analítica con una cuenta Administrador de Microsoft y seleccionar `intentos_pago`. El panel muestra hasta 50 decisiones procesadas mediante consulta periódica, junto a fecha, resultado, partición y offset. No muestra identidad de usuario, clave de intento ni tokens. El contador es el tamaño de la vista reciente, no el total del broker.
2. En una sesión separada, ingresar con un cliente de ensayo que tenga productos en el carrito y no tenga una compra para recuperar. Abrir la pestaña Red.
3. Pulsar **Comprar con Webpay** tres veces de manera intencional, por ejemplo en los segundos 0, 1 y 2. Cada clic reinicia la espera de cinco segundos y genera una clave distinta. El botón sigue disponible mientras muestra **Esperando...**. Los reintentos automáticos de red reutilizan la clave original.
4. Verificar que el tercer evento observado es **BLOQUEADO**, la interfaz indica el tiempo restante y se deshabilita **Comprar con Webpay**. Durante esta demostración, Red solo debe mostrar validaciones y consultas de antifraude. Los dos primeros eventos pueden verse como **AUTORIZADO** en el panel aunque sus permisos ya hayan sido reemplazados por clics posteriores.
5. Verificar en la base de ensayo, con consultas de solo lectura, tres registros de `antifraude_evento`, la alerta con referencia `KAFKA_WEBPAY` y el vencimiento de `antifraude_bloqueo`. Un clic rechazado durante el bloqueo no agrega otro evento ni modifica el vencimiento.
6. El contador avanza localmente y el botón vuelve a estar disponible cuando Pago confirma el desbloqueo. Para demostrar solo el antifraude, detenerse ahí. Para ensayar el flujo completo en Webpay integración, pulsar una vez y esperar cinco segundos. El frontend vuelve a consultar el permiso antes de iniciar la compra y redirige automáticamente si sigue autorizado. La prueba automatizada comprueba el envío del formulario con dobles HTTP y de navegador.

Una cuenta con un checkout bloqueante debe retomar esa operación desde el carrito. La recuperación conserva el estado del pago hasta obtener evidencia de un resultado terminal.

## Pruebas aisladas

La suite `AntifraudeKafkaMySqlTest` requiere `SNKRLAB_FASE4_ISOLATED=true`, MySQL en `127.0.0.1:33364/snkrlab_fase4_test` y Kafka en `127.0.0.1:39092` con el tópico preparado. Inicializa el esquema previo y aplica la migración cuando encuentra una base vacía. Usa relojes controlados y dobles de Órdenes y Transbank. `CheckoutMySqlTest` usa una base separada `snkrlab_fase3_test` en el mismo MySQL aislado y verifica concurrencia del carrito y confirmaciones repetidas. Mantener el acceso a ambos servicios de ensayo limitado a loopback.

El historial y las claves de deduplicación se conservan. Antes de establecer una política de purga, definir la retención de Kafka, el horizonte de reintentos y la auditoría requerida. Las validaciones pendientes no habilitan Webpay durante una caída o un retraso del consumidor.
