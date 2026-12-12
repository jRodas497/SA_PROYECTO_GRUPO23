# ADR-001: Monolito modular con arquitectura hexagonal

- **Estado:** aceptado
- **Fecha:** 2026-12-10
- **Aceptado:** 2026-12-12, por el equipo

## Contexto

La plataforma vende boletos de asientos numerados y tiene cinco áreas con reglas propias: Catálogo, Inventario, Órdenes, Pagos y Notificaciones. En esta fase todo tiene que poder levantarse y probarse con poca infraestructura, pero en la Fase 2 algunos módulos saldrán como servicios aparte, así que no conviene mezclarlos desde el inicio.

## Factores de decisión

1. **Operación sencilla:** un solo ejecutable que se compila, arranca y depura.
2. **Límites claros:** poder sacar un módulo después sin desenredar todo.
3. **Reglas de negocio probables sin infraestructura:** el dominio se prueba sin base de datos ni servidor.
4. **Trabajo en paralelo:** cada módulo avanza sin tocar el código de los otros.

## Alternativas consideradas

| Alternativa | Cómo funciona | A favor | En contra |
|---|---|---|---|
| **A. Monolito en capas** | controladores, servicios y repositorios compartidos por todo | es lo más rápido de empezar | los módulos terminan leyendo tablas y clases de los demás; separarlos después cuesta mucho |
| **B. Monolito modular hexagonal** | un ejecutable, módulos separados por paquete y por esquema, con puertos y adaptadores | una sola operación y límites que se pueden revisar con pruebas | hay más interfaces y clases de ensamblado |
| **C. Microservicios desde el inicio** | un servicio por área | cada uno se despliega y escala solo | red, despliegue y consistencia distribuida antes de tener las reglas de negocio |

## Decisión

Usar la **alternativa B**.

- **Un ejecutable** (`monolito/`) que arranca Spring Boot, atiende gRPC y ensambla los módulos en `ticketera.plataforma.configuracion`.
- **Módulos Maven** para el código de cada área: `nucleo-plataforma` (Catálogo) y `nucleo-operacion` (Notificaciones). Inventario está en desarrollo y se sumará como otro módulo.
- **Paquetes hexagonales** dentro de cada área: `ticketera.<modulo>.dominio`, `.aplicacion` (casos de uso y puertos) y `.adaptador` (gRPC, JDBC y lo demás).
- **Un esquema de PostgreSQL por módulo** (`catalogo`, `inventario`, `ordenes`, `pagos`, `notificaciones`), cada uno con sus propias migraciones. Un módulo no lee las tablas de otro: usa sus puertos.
- La comunicación entre módulos va por **puertos en memoria** o por **eventos** que salen de una Outbox (ADR-006).

## Evidencia

- `monolito/src/test/java/ticketera/plataforma/arquitectura/ReglasArquitecturaTest.java` revisa con ArchUnit tres reglas sobre las clases compiladas:
  - el dominio no depende de Spring, JDBC, Kafka, gRPC, Jackson ni Avro;
  - la capa de aplicación no depende de adaptadores;
  - ningún módulo usa los adaptadores de otro, salvo el paquete de ensamblado.
- Los casos de uso se prueban sin base de datos: `ListarEventosTest` (con `CatalogoEnMemoria`) y `EmitirBoletoTest`.
- `MigracionesPorModuloTest` comprueba contra un PostgreSQL real que cada módulo se migra en su esquema.
- Los esquemas se crean en `infra/postgres/init/01-esquemas.sql` y la lista de módulos está en `ModulosDePersistencia`.

## Consecuencias

- **Positivas:**
  - Hay un solo proceso que arrancar, mirar en los registros y depurar.
  - Dentro de un módulo, una transacción local basta para guardar el cambio y su evento.
  - Un límite roto en el código Java hace fallar las pruebas.
- **Negativas:**
  - Todos los módulos comparten el mismo usuario de PostgreSQL: la separación de tablas se respeta por convención, ArchUnit no revisa el SQL.
  - Una caída o falta de memoria del proceso afecta a todos los módulos a la vez.
  - Hay más clases de ensamblado y puertos que en un monolito en capas.
- **Para la Fase 2:** un módulo que se extraiga se lleva su esquema, sus migraciones y sus eventos. Los puertos que hoy son llamadas en memoria pasan a ser llamadas de red (ADR-004).

## Seguimiento

- Inventario, Órdenes, Pagos y Notificaciones ya siguen la misma estructura y pasan las reglas de ArchUnit.
- Para la Fase 2: evaluar un usuario de base de datos por módulo para que el propio PostgreSQL impida leer esquemas ajenos.
