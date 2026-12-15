# Ensayo de concurrencia (no es la evidencia oficial)

Fecha: 2026-12-10. Sirve para comprobar que el script de T21 y la observabilidad funcionan con el código de Inventario.

**Qué se ejecutó:** una copia temporal, fuera del repositorio, formada por `develop` más los cambios de Operación, más el núcleo de la rama `feature/inventario-nucleo`, más un adaptador gRPC mínimo y una semilla de asientos escritos solo para este ensayo. Infraestructura real de Compose, JWT real de Keycloak.

**Resultado:** 200 solicitudes simultáneas, 1 éxito, 199 `FAILED_PRECONDITION`, 0 respuestas inesperadas; en PostgreSQL, 1 reserva y 1 `ReservaCreada` en la Outbox.

**Por qué no es oficial:** el adaptador gRPC de Inventario del equipo todavía no existe y el monolito no corría dentro de Compose. Hay que repetir `pruebas/concurrencia/ejecutar.sh` cuando ambas cosas estén integradas.

`flujo.txt` es la salida de `pruebas/flujo/flujo_compra.py` contra ese mismo ensayo.
