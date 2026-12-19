# ADR-004: Módulos a extraer en la Fase 2

- **Estado:** reemplazado por el [ADR-007](ADR-007-servicios-extraidos-y-lenguajes.md). Fue una decisión conjunta, revisada por el equipo el 2026-12-12.
- **Fecha:** 2026-12-10
- **Alcance:** solo la decisión. En la Fase 1 no se extrae nada.

## Contexto

La Fase 1 es un monolito modular: un despliegue, un esquema PostgreSQL por módulo y comunicación por puertos o eventos. En la Fase 2 habrá que sacar algunos módulos a servicios propios. Conviene elegir por motivos concretos y no extraer todo.

## Criterios

1. **Carga distinta:** el módulo necesita escalar de forma independiente.
2. **Aislamiento de fallas:** su caída o lentitud no debería arrastrar al resto.
3. **Costo de extracción:** cuánto acoplamiento síncrono hay que romper.
4. **Riesgo de consistencia:** si la extracción parte una transacción que hoy es local.

## Evaluación

| Módulo | Carga distinta | Aislamiento | Costo de extraer | Riesgo de consistencia |
|---|---|---|---|---|
| Inventario | **Alta:** la ráfaga al abrir una venta cae aquí | Alto | Medio: Órdenes lo llama por puerto (`GestionReservas`, ya idempotente) | Bajo: la protección contra sobreventa vive entera en su esquema (ADR-002) |
| Notificaciones | Baja y diferible | **Alto:** emitir boletos puede retrasarse sin frenar las ventas | **Bajo:** una operación de entrada y una Outbox propia | Bajo: unicidad en su esquema |
| Pagos | Media | Alto si se conecta un proveedor real | Medio | Medio: cobros tardíos y reversos |
| Órdenes | Media | Bajo: es el orquestador y depende de todos | Alto | Alto |
| Catálogo | Lecturas altas, cacheables | Bajo | Bajo | Bajo |

## Alternativas

- **A. Extraer Notificaciones e Inventario.** Uno barato que valida el camino y el que resuelve el problema de carga.
- **B. Extraer Pagos e Inventario.** Tiene más sentido si en la Fase 2 entra un proveedor de pagos real; hoy el cobro es simulado.
- **C. Extraer los cinco.** Multiplica despliegues y fallas distribuidas sin un motivo para la mayoría.

## Decisión

Alternativa **A**: primero **Notificaciones** y después **Inventario**. Catálogo, Órdenes y Pagos se quedan en el monolito.

## Qué habrá que hacer

- **Notificaciones:** reemplazar la llamada en proceso a `EmitirBoleto` por una llamada gRPC o por el consumo de un evento. Mover su esquema a su propia base.
- **Inventario:** publicar los puertos `obtenerVigente`, `confirmar` y `liberar` como RPC con plazos y reintentos. Son idempotentes, así que reintentar es seguro.

## Consecuencias

- **Positivas:** Inventario escala solo durante las ventas; un fallo al emitir boletos no detiene las compras.
- **Negativas:** aparecen fallas de red entre Órdenes e Inventario que hoy no existen, y hay dos despliegues más que operar y observar.
- **Revisar si** las mediciones de carga muestran otro cuello de botella o entra un proveedor de pagos real.
