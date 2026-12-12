#!/usr/bin/env python3
"""Prueba complementaria de la ráfaga: completa la compra de la reserva ganadora y verifica que hay una sola venta
y un solo boleto para el asiento.

Uso: pruebas/concurrencia/completar_compra.py CARPETA_DE_EVIDENCIA
La carpeta es la que dejó ejecutar.sh. Hay que correrlo antes de que la reserva venza (10 minutos).
Códigos de salida: 0 pasa, 1 falla, 2 no se puede ejecutar.
"""

import sys
import tempfile
import uuid
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "flujo"))
import flujo_compra as flujo  # noqa: E402


def parametros(carpeta):
    lineas = (carpeta / "parametros.txt").read_text().splitlines()
    return {clave: valor.strip() for clave, _, valor in (linea.partition(":") for linea in lineas)}


def completar(datos):
    corrida, evento, asiento = datos["corrida"], datos["evento"], datos["asiento"]
    for valor in (corrida, evento, asiento):
        flujo.exigir(valor.replace("-", "").isalnum(), f"valor no permitido en parametros.txt: {valor}")
    del_asiento = f"evento_id = '{evento}' AND asiento_id = '{asiento}'"

    reserva = flujo.sql(f"SELECT reserva_id FROM inventario.reservas WHERE {del_asiento}"
                        f" AND request_id LIKE '{corrida}-%' AND estado = 'ACTIVA'")
    if not reserva:
        raise flujo.Bloqueado("la corrida no tiene una reserva activa (¿ya venció o ya se compró?)")
    reserva = str(uuid.UUID(reserva))

    with tempfile.TemporaryDirectory() as temporal:
        token = flujo.token_de("comprador1", temporal)
        creada = flujo.grpcurl(flujo.ORDENES, "CrearOrden",
                               {"reserva_id": reserva, "clave_idempotencia": str(uuid.uuid4())}, token)
        flujo.exigir(creada.ok, creada.error)
        orden_id = str(uuid.UUID(creada.datos["orden"]["ordenId"]))
        orden = flujo.esperar_orden(token, orden_id, {"ESTADO_ORDEN_COMPLETADA", "ESTADO_ORDEN_RECHAZADA",
                                                      "ESTADO_ORDEN_COMPENSADA"})
    flujo.exigir(orden["estado"] == "ESTADO_ORDEN_COMPLETADA", f"estado final {orden['estado']}")

    estado = flujo.sql(f"SELECT estado FROM inventario.asientos_evento WHERE {del_asiento}")
    ventas = flujo.contar("inventario.reservas", f"{del_asiento} AND estado = 'CONFIRMADA'")
    boletos = flujo.contar("notificaciones.boletos", del_asiento)
    informe = [f"corrida:                {corrida}",
               f"reserva ganadora:       {reserva}",
               f"orden:                  {orden_id}",
               f"estado del asiento:     {estado}  (esperado VENDIDO)",
               f"reservas confirmadas:   {ventas}  (esperado 1)",
               f"boletos del asiento:    {boletos}  (esperado 1)"]
    flujo.exigir(estado == "VENDIDO" and ventas == 1 and boletos == 1, "\n".join(informe))
    return informe


def main():
    if len(sys.argv) != 2:
        print(__doc__)
        sys.exit(2)
    carpeta = Path(sys.argv[1])
    if not (carpeta / "parametros.txt").is_file():
        print(f"NO SE PUEDE EJECUTAR: no existe {carpeta / 'parametros.txt'}")
        sys.exit(2)
    try:
        texto, codigo = "\n".join(completar(parametros(carpeta)) + ["RESULTADO: PASA"]), 0
    except flujo.Bloqueado as motivo:
        texto, codigo = f"NO SE PUEDE EJECUTAR: {motivo}", 2
    except AssertionError as motivo:
        texto, codigo = f"{motivo}\nRESULTADO: FALLA", 1
    print(texto)
    (carpeta / "compra_ganadora.txt").write_text(texto + "\n")
    sys.exit(codigo)


if __name__ == "__main__":
    main()
