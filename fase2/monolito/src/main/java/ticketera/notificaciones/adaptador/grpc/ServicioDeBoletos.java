package ticketera.notificaciones.adaptador.grpc;

import com.google.protobuf.Timestamp;
import com.google.rpc.Code;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.StreamObserver;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Instant;
import java.util.Locale;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ticketera.notificaciones.aplicacion.ValidarBoleto;
import ticketera.notificaciones.aplicacion.ValidarBoleto.Decision;
import ticketera.notificaciones.aplicacion.ValidarBoleto.Escaneo;
import ticketera.notificaciones.aplicacion.ValidarBoleto.Resultado;
import ticketera.notificaciones.dominio.ErrorNotificaciones;
import ticketera.plataforma.grpc.ErroresGrpc;
import ticketera.plataforma.seguridad.ContextoDeSeguridad;
import ticketera.plataforma.seguridad.PrincipalAutenticado;
import ticketera.v1.BoletosServiceGrpc;
import ticketera.v1.ResultadoValidacion;
import ticketera.v1.ValidarBoletoRequest;
import ticketera.v1.ValidarBoletoResponse;

/** ServicioDeBoletos atiende la validación de boletos en la entrada; el rol lo exige MatrizDePermisos antes de llegar aquí */
public class ServicioDeBoletos extends BoletosServiceGrpc.BoletosServiceImplBase {

    /** LOG registra cada decisión con el id del boleto, nunca con el código QR leído */
    private static final Logger LOG = LoggerFactory.getLogger(ServicioDeBoletos.class);

    /** METRICA cuenta escaneos; en Prometheus es ticketera_boletos_validados_total{resultado} */
    static final String METRICA = "ticketera.boletos.validados";

    /** REPETIDO es el resultado de la métrica para el reintento de una lectura ya aceptada: no es otra persona que entró */
    static final String REPETIDO = "repetido";

    private final ValidarBoleto validarBoleto;
    private final MeterRegistry registro;

    /** ServicioDeBoletos deja en cero los contadores de cada resultado, para que las consultas tengan serie desde el inicio */
    public ServicioDeBoletos(ValidarBoleto validarBoleto, MeterRegistry registro) {
        this.validarBoleto = validarBoleto;
        this.registro = registro;
        for (Decision decision : Decision.values()) {
            registro.counter(METRICA, "resultado", etiqueta(decision));
        }
        registro.counter(METRICA, "resultado", REPETIDO);
    }

    /** validarBoleto decide si la persona entra; la identidad de quien escanea sale del token, no de la petición */
    @Override
    public void validarBoleto(ValidarBoletoRequest peticion, StreamObserver<ValidarBoletoResponse> respuesta) {
        ValidarBoletoResponse contenido;
        try {
            String personal = ContextoDeSeguridad.principalActual()
                    .map(PrincipalAutenticado::sub)
                    .orElseThrow(ErroresGrpc::tokenInvalido);
            Resultado resultado = validarBoleto.ejecutar(new Escaneo(peticion.getCodigoQr(), peticion.getEventoId(),
                    escaneo(peticion.getEscaneoId()), personal));
            anotar(resultado);
            contenido = mensaje(resultado);
        } catch (ErrorNotificaciones negocio) {
            respuesta.onError(traducir(negocio));
            return;
        } catch (StatusRuntimeException contrato) {
            respuesta.onError(contrato);
            return;
        } catch (RuntimeException inesperada) {
            LOG.error("Falló ValidarBoleto", inesperada);
            respuesta.onError(ErroresGrpc.errorInterno());
            return;
        }
        respuesta.onNext(contenido);
        respuesta.onCompleted();
    }

    private void anotar(Resultado resultado) {
        registro.counter(METRICA, "resultado", resultado.repetido() ? REPETIDO : etiqueta(resultado.decision()))
                .increment();
        if (resultado.boleto() == null) {
            LOG.info("Boleto rechazado en la entrada: {}", resultado.decision());
        } else {
            LOG.info("Boleto {} en la entrada: {}{}", resultado.boleto().boletoId(), resultado.decision(),
                    resultado.repetido() ? " (lectura repetida)" : "");
        }
    }

    private static String etiqueta(Decision decision) {
        return decision.name().toLowerCase(Locale.ROOT);
    }

    private static UUID escaneo(String valor) {
        ErrorNotificaciones.requerido(valor, "escaneo_id");
        try {
            return UUID.fromString(valor);
        } catch (IllegalArgumentException formato) {
            throw new ErrorNotificaciones(ErrorNotificaciones.Motivo.ARGUMENTO_INVALIDO, "escaneo_id no es un UUID");
        }
    }

    /** traducir solo espera argumentos inválidos; los demás motivos son de la emisión y aquí serían un defecto */
    private static StatusRuntimeException traducir(ErrorNotificaciones error) {
        if (error.motivo() == ErrorNotificaciones.Motivo.ARGUMENTO_INVALIDO) {
            return ErroresGrpc.crear(Code.INVALID_ARGUMENT, error.motivo().name(), error.getMessage());
        }
        LOG.error("Falló ValidarBoleto por un motivo de la emisión", error);
        return ErroresGrpc.errorInterno();
    }

    private static ValidarBoletoResponse mensaje(Resultado resultado) {
        ValidarBoletoResponse.Builder mensaje = ValidarBoletoResponse.newBuilder()
                .setResultado(switch (resultado.decision()) {
                    case ACEPTADO -> ResultadoValidacion.RESULTADO_VALIDACION_ACEPTADO;
                    case YA_USADO -> ResultadoValidacion.RESULTADO_VALIDACION_YA_USADO;
                    case OTRO_EVENTO -> ResultadoValidacion.RESULTADO_VALIDACION_OTRO_EVENTO;
                    case NO_RECONOCIDO -> ResultadoValidacion.RESULTADO_VALIDACION_NO_RECONOCIDO;
                });
        if (resultado.boleto() != null) {
            Instant usadoEn = resultado.uso().usadoEn();
            mensaje.setBoletoId(resultado.boleto().boletoId().toString())
                    .setAsientoId(resultado.boleto().asientoId())
                    .setUsadoEn(Timestamp.newBuilder()
                            .setSeconds(usadoEn.getEpochSecond())
                            .setNanos(usadoEn.getNano()));
        }
        return mensaje.build();
    }
}
