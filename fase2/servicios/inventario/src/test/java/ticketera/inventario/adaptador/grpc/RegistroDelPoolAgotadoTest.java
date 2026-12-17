package ticketera.inventario.adaptador.grpc;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import io.grpc.stub.StreamObserver;
import java.net.ConnectException;
import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.time.Clock;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.transaction.CannotCreateTransactionException;
import ticketera.inventario.aplicacion.GestionReservas;
import ticketera.plataforma.seguridad.RegistroCapturado;
import ticketera.v1.ConfirmarReservaRequest;

/** RegistroDelPoolAgotadoTest comprueba qué escribe el servicio en el registro según la falla inesperada */
class RegistroDelPoolAgotadoTest {

    /** LOGGER es el nombre del registro de la clase que atiende las llamadas */
    private static final String LOGGER = ServicioDeInventario.class.getName();

    /** elPoolAgotadoNoEscribeErrorNiTrazaYDejaUnaSolaLineaDebug verifica la consulta pública y la rama compartida */
    @Test
    void elPoolAgotadoNoEscribeErrorNiTrazaYDejaUnaSolaLineaDebug() {
        try (RegistroCapturado registro = new RegistroCapturado(LOGGER)) {
            ServicioDeInventario.responder("ObtenerDisponibilidad", observador(), () -> {
                throw new CannotGetJdbcConnectionException("sin conexión", poolAgotado());
            });

            assertThat(registro.eventos(Level.ERROR)).isEmpty();
            assertThat(registro.todos()).noneMatch(evento -> evento.getThrowableProxy() != null);
            assertThat(registro.todos()).hasSize(1);
            ILoggingEvent linea = registro.todos().get(0);
            assertThat(linea.getLevel()).isEqualTo(Level.DEBUG);
            assertThat(linea.getFormattedMessage()).contains("ObtenerDisponibilidad");
        }
    }

    /** elPoolAgotadoDelPuertoInternoTampocoEscribeError verifica la confirmación con el servicio interno real */
    @Test
    void elPoolAgotadoDelPuertoInternoTampocoEscribeError() {
        GestionReservas gestion = new GestionReservas(null, null, null, Clock.systemUTC()) {
            /** confirmar simula el pool agotado al abrir la transacción */
            @Override
            public ResultadoConfirmacion confirmar(UUID reservaId, UUID ordenId) {
                throw new CannotCreateTransactionException("sin transacción", poolAgotado());
            }
        };
        ConfirmarReservaRequest peticion = ConfirmarReservaRequest.newBuilder()
                .setReservaId(UUID.randomUUID().toString())
                .setOrdenId(UUID.randomUUID().toString())
                .build();

        try (RegistroCapturado registro = new RegistroCapturado(LOGGER)) {
            new ServicioDeInventarioInterno(gestion).confirmarReserva(peticion, observador());

            assertThat(registro.eventos(Level.ERROR)).isEmpty();
            assertThat(registro.todos()).noneMatch(evento -> evento.getThrowableProxy() != null);
            assertThat(registro.eventos(Level.DEBUG)).hasSize(1);
            assertThat(registro.eventos(Level.DEBUG).get(0).getFormattedMessage()).contains("ConfirmarReserva");
        }
    }

    /** otraFallaInesperadaSigueEscribiendoErrorConTraza verifica una falla sin relación con el pool */
    @Test
    void otraFallaInesperadaSigueEscribiendoErrorConTraza() {
        try (RegistroCapturado registro = new RegistroCapturado(LOGGER)) {
            ServicioDeInventario.responder("ReservarAsiento", observador(), () -> {
                throw new IllegalStateException("falla cualquiera");
            });

            assertThat(registro.eventos(Level.ERROR)).hasSize(1);
            ILoggingEvent error = registro.eventos(Level.ERROR).get(0);
            assertThat(error.getFormattedMessage()).contains("ReservarAsiento");
            assertThat(error.getThrowableProxy()).isNotNull();
            assertThat(error.getThrowableProxy().getMessage()).isEqualTo("falla cualquiera");
        }
    }

    /** unaBaseCaidaSigueEscribiendoErrorConTraza verifica que la base caída no se confunde con el pool agotado */
    @Test
    void unaBaseCaidaSigueEscribiendoErrorConTraza() {
        try (RegistroCapturado registro = new RegistroCapturado(LOGGER)) {
            ServicioDeInventario.responder("ObtenerDisponibilidad", observador(), () -> {
                throw new CannotGetJdbcConnectionException("sin conexión", new SQLTransientConnectionException(
                        "Connection is not available", new ConnectException("Connection refused")));
            });
            ServicioDeInventario.responder("ObtenerDisponibilidad", observador(), () -> {
                throw new IllegalStateException(new SQLException("perdida", "08006"));
            });

            assertThat(registro.eventos(Level.ERROR)).hasSize(2)
                    .allMatch(evento -> evento.getThrowableProxy() != null);
            assertThat(registro.eventos(Level.DEBUG)).isEmpty();
        }
    }

    /** poolAgotado arma la excepción que lanza Hikari cuando vence la espera de una conexión */
    private static SQLTransientConnectionException poolAgotado() {
        return new SQLTransientConnectionException("Connection is not available, request timed out after 1000ms");
    }

    /** observador crea un receptor que ignora lo que recibe, porque aquí solo importa el registro */
    private static <T> StreamObserver<T> observador() {
        return new StreamObserver<>() {
            /** onNext descarta el mensaje */
            @Override
            public void onNext(T valor) {
            }

            /** onError descarta el error */
            @Override
            public void onError(Throwable falla) {
            }

            /** onCompleted no hace nada */
            @Override
            public void onCompleted() {
            }
        };
    }
}
