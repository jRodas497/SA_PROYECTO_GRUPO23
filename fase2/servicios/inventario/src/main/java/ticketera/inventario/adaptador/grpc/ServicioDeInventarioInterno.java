package ticketera.inventario.adaptador.grpc;

import static ticketera.inventario.dominio.ErrorInventario.requerido;

import io.grpc.stub.StreamObserver;
import java.util.UUID;
import ticketera.inventario.aplicacion.GestionReservas;
import ticketera.inventario.dominio.ErrorInventario;
import ticketera.inventario.dominio.ErrorInventario.Motivo;
import ticketera.v1.ConfirmarReservaRequest;
import ticketera.v1.ConfirmarReservaResponse;
import ticketera.v1.InventarioInternoServiceGrpc;
import ticketera.v1.LiberarReservaRequest;
import ticketera.v1.LiberarReservaResponse;
import ticketera.v1.ObtenerReservaVigenteRequest;
import ticketera.v1.ObtenerReservaVigenteResponse;
import ticketera.v1.ResultadoConfirmacion;
import ticketera.v1.ResultadoLiberacion;

/** ServicioDeInventarioInterno atiende las operaciones sobre una reserva que usa la Saga de Órdenes, sin token de usuario */
public class ServicioDeInventarioInterno extends InventarioInternoServiceGrpc.InventarioInternoServiceImplBase {

    private final GestionReservas gestionReservas;

    /** ServicioDeInventarioInterno recibe la gestión de reservas */
    public ServicioDeInventarioInterno(GestionReservas gestionReservas) {
        this.gestionReservas = gestionReservas;
    }

    /** obtenerReservaVigente responde los datos de una reserva activa y sin vencer del comprador indicado */
    @Override
    public void obtenerReservaVigente(ObtenerReservaVigenteRequest peticion,
            StreamObserver<ObtenerReservaVigenteResponse> respuesta) {
        ServicioDeInventario.responder("ObtenerReservaVigente", respuesta, () -> {
            GestionReservas.ReservaVigente reserva = gestionReservas.obtenerVigente(
                    identificador(peticion.getReservaId(), "reservaId"), peticion.getCompradorId());
            return ObtenerReservaVigenteResponse.newBuilder()
                    .setReservaId(reserva.reservaId().toString())
                    .setEventoId(reserva.eventoId())
                    .setAsientoId(reserva.asientoId())
                    .setZonaId(reserva.zonaId())
                    .setExpiresAt(ServicioDeInventario.marca(reserva.expiresAt()))
                    .build();
        });
    }

    /** confirmarReserva vende el asiento a la orden, o dice que la reserva ya no se puede vender */
    @Override
    public void confirmarReserva(ConfirmarReservaRequest peticion,
            StreamObserver<ConfirmarReservaResponse> respuesta) {
        ServicioDeInventario.responder("ConfirmarReserva", respuesta, () -> ConfirmarReservaResponse.newBuilder()
                .setResultado(switch (gestionReservas.confirmar(
                        identificador(peticion.getReservaId(), "reservaId"),
                        identificador(peticion.getOrdenId(), "ordenId"))) {
                    case CONFIRMADA -> ResultadoConfirmacion.RESULTADO_CONFIRMACION_CONFIRMADA;
                    case NO_VIGENTE -> ResultadoConfirmacion.RESULTADO_CONFIRMACION_NO_VIGENTE;
                })
                .build());
    }

    /** liberarReserva deja libre el asiento de una reserva sin vender, o dice que ya estaba libre */
    @Override
    public void liberarReserva(LiberarReservaRequest peticion, StreamObserver<LiberarReservaResponse> respuesta) {
        ServicioDeInventario.responder("LiberarReserva", respuesta, () -> LiberarReservaResponse.newBuilder()
                .setResultado(switch (gestionReservas.liberar(
                        identificador(peticion.getReservaId(), "reservaId"))) {
                    case LIBERADA -> ResultadoLiberacion.RESULTADO_LIBERACION_LIBERADA;
                    case YA_LIBRE -> ResultadoLiberacion.RESULTADO_LIBERACION_YA_LIBRE;
                })
                .build());
    }

    /** identificador convierte el texto recibido en un UUID, o lo rechaza como argumento inválido */
    private static UUID identificador(String valor, String campo) {
        requerido(valor, campo);
        try {
            return UUID.fromString(valor);
        } catch (IllegalArgumentException ilegible) {
            throw new ErrorInventario(Motivo.ARGUMENTO_INVALIDO, campo + " no es un identificador válido");
        }
    }
}
