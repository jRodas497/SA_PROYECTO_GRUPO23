# Plantilla de postmortem

Se escribe un postmortem cuando se gastó presupuesto de un SLO, cuando una alerta crítica estuvo activa más de 15 minutos, o cuando en un ensayo una alerta no llegó, llegó tarde o llegó sin hacer falta. Se copia esta plantilla a `docs/evidencias/postmortem/<AAAAMMDD>-<nombre-corto>.md` y se llena con datos medidos. Lo que no se sabe se deja como "no se midió" en vez de adivinarlo.

El postmortem no busca culpables: describe qué hizo el sistema y qué se cambia para que no vuelva a pasar.

---

# Postmortem: <qué falló, en pocas palabras>

| Campo | Valor |
|---|---|
| Fecha (UTC) | |
| Duración del impacto | |
| Severidad | crítica / advertencia |
| SLO afectado | Compra / ReservarAsiento / ninguno |
| Presupuesto gastado | % del presupuesto de 24 h, de `ticketera-slo` |
| Alertas que llegaron | |
| ¿Fue un ensayo? | sí / no |
| Estado | borrador / revisado / acciones cerradas |

## Resumen

Dos o tres oraciones: qué vio la gente que compraba, cuánto duró y qué lo causó.

## Impacto

- Compras afectadas: llamadas con error del servidor, de `ticketera-slo`, panel "Llamadas de la compra por método".
- Reservas lentas: de `ticketera-slo`, panel "p95 de ReservarAsiento".
- Datos: ¿se perdió o duplicó algo? Revisar con la auditoría de sobreventa y el estado de las órdenes.

## Línea de tiempo

Horas en UTC, sacadas de Prometheus, Alertmanager, los logs o el registro del ensayo. Una fila por hecho.

| Hora (UTC) | Qué pasó | De dónde sale el dato |
|---|---|---|
| | Empieza la falla | |
| | Primera señal (métrica, log o alerta) | |
| | Llega el correo | |
| | Alguien empieza a revisar | |
| | Se sabe la causa | |
| | Se aplica el arreglo | |
| | El servicio vuelve | |
| | La alerta se resuelve | |

## Detección

- ¿Qué alerta llegó primero? ¿Era la esperada?
- ¿Cuánto tardó, comparado con la tabla del [runbook](operacion-runbook.md#índice)?
- ¿Llegaron alertas de más? ¿El correo agrupó bien?
- Si no llegó ninguna, ¿qué métrica lo habría mostrado?

## Causa

Qué falló y por qué. Si hay una traza o una línea de log que lo muestra, se pega su `trace_id` o `correlationId`, no la línea completa. Sin tokens, correos ni direcciones IP.

## Qué se hizo

Los comandos que se corrieron para corregirlo, en orden, y la sección del runbook que se siguió. Si el runbook no tenía el caso o estaba mal, se anota aquí.

## Qué salió bien

## Qué salió mal

## Acciones

| Acción | Tipo | Responsable | Fecha límite | Estado |
|---|---|---|---|---|
| | prevenir / detectar antes / corregir más rápido / documentar | | | abierta |

Tipos de acción:

- **Prevenir:** cambio de código o de configuración para que no vuelva a pasar.
- **Detectar antes:** una alerta nueva, otro umbral o un panel nuevo. Si cambia un umbral, se actualizan el [ADR-018](adr/ADR-018-slos-y-alertas.md) y las pruebas de `reglas/pruebas/`.
- **Corregir más rápido:** un paso nuevo en el runbook o un script.
- **Documentar:** lo que faltaba en el runbook o en este repositorio.

## Evidencia

Capturas de los dashboards, salida de `ensayo.sh` o de `kubectl`, con la ruta de cada archivo dentro de `docs/evidencias/`.
