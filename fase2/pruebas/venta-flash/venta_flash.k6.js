// Venta flash: 500 usuarios virtuales durante 2 minutos contra un evento de 1,000 asientos (ADR-012).
// Se ejecuta con ejecutar.sh, que crea el evento, prepara las identidades y revisa las bases de datos.
//
// Fases: en la subida cada usuario entra, mira el mapa y espera; la venta abre para todos a la vez y dura SOSTENIDO_S;
// en la bajada ya no se reserva, solo terminan las compras en curso. La latencia se mide únicamente con la venta abierta.
import grpc from 'k6/net/grpc';
import exec from 'k6/execution';
import { sleep } from 'k6';
import { SharedArray } from 'k6/data';
import { Counter, Rate, Trend } from 'k6/metrics';

const DIRECCION = __ENV.GRPC_DIRECCION;
const EVENTO = __ENV.EVENTO_ID;
const CORRIDA = __ENV.CORRIDA;
const VUS = Number(__ENV.VUS || 500);
const SUBIDA_S = Number(__ENV.SUBIDA_S || 30);
const SOSTENIDO_S = Number(__ENV.SOSTENIDO_S || 120);
const BAJADA_S = Number(__ENV.BAJADA_S || 10);
const COMPRA_MAXIMA_S = Number(__ENV.COMPRA_MAXIMA_S || 90);

// Objetivos del ADR-012: uno para todas las respuestas válidas y otro para las reservas logradas, que caen en la apertura
const OBJETIVO_P95_MS = Number(__ENV.OBJETIVO_P95_MS);
const OBJETIVO_P95_LOGRADAS_MS = Number(__ENV.OBJETIVO_P95_LOGRADAS_MS);

// Mezcla de la venta (ADR-012): una de cada diez acciones mira el mapa, tres de cada diez reservas van al palco y entre
// una acción y la siguiente cada usuario espera medio segundo en promedio
const PROPORCION_MAPA = Number(__ENV.PROPORCION_MAPA || 0.1);
const PROPORCION_PALCO = Number(__ENV.PROPORCION_PALCO || 0.3);
const PAUSA_MEDIA_S = Number(__ENV.PAUSA_MEDIA_S || 0.5);

const INTENTOS = 3;
// Quien ya tiene un asiento apartado insiste más al crear la orden: el contrato le dice que reintente con la misma reserva
const INTENTOS_COMPRA = Number(__ENV.INTENTOS_COMPRA || 6);
const PLAZO = '5s';
const FINALES = ['COMPLETADA', 'RECHAZADA', 'EXPIRADA', 'COMPENSADA'].map((e) => `ESTADO_ORDEN_${e}`);

// Latencia de ReservarAsiento, por llamada. La población del objetivo es reservar_ms: reservas y rechazos por asiento ocupado
const reservarMs = new Trend('reservar_ms');
const reservaLogradaMs = new Trend('reservar_lograda_ms');
const asientoOcupadoMs = new Trend('reservar_ocupado_ms');
const reservaFallidaMs = new Trend('reservar_fallida_ms');
const mapaMs = new Trend('mapa_ms');
const crearOrdenMs = new Trend('crear_orden_ms');
const compraMs = new Trend('compra_completa_ms');

const reservasLogradas = new Counter('reservas_logradas');
const asientosOcupados = new Counter('asientos_ocupados');
const rechazosPorSaturacion = new Counter('rechazos_por_saturacion');
const erroresTecnicos = new Counter('errores_tecnicos');
const respuestasInvalidas = new Counter('respuestas_invalidas');
const reintentos = new Counter('reintentos');
const comprasCompletadas = new Counter('compras_completadas');
const comprasNoCompletadas = new Counter('compras_no_completadas');
const usuariosEnVenta = new Counter('usuarios_en_venta');
const reservarSinRespuestaValida = new Rate('reservar_sin_respuesta_valida');

const identidades = new SharedArray('identidades', () => JSON.parse(open(__ENV.IDENTIDADES)));
const cliente = new grpc.Client();
cliente.load(['/proto'], 'inventario.proto', 'ordenes.proto');

export const options = {
  scenarios: {
    venta: {
      executor: 'ramping-vus',
      startVUs: 0,
      stages: [
        { duration: `${SUBIDA_S}s`, target: VUS },
        { duration: `${SOSTENIDO_S}s`, target: VUS },
        { duration: `${BAJADA_S}s`, target: 0 },
      ],
      gracefulRampDown: `${COMPRA_MAXIMA_S}s`,
      gracefulStop: `${COMPRA_MAXIMA_S}s`,
    },
  },
  thresholds: {
    reservar_ms: [`p(95)<${OBJETIVO_P95_MS}`],
    reservar_lograda_ms: [`p(95)<${OBJETIVO_P95_LOGRADAS_MS}`],
    reservar_sin_respuesta_valida: ['rate<=0.01'],
    respuestas_invalidas: ['count==0'],
    usuarios_en_venta: [`count==${VUS}`],
  },
  summaryTrendStats: ['count', 'min', 'avg', 'med', 'p(90)', 'p(95)', 'p(99)', 'max'],
};

let conectado = false;
let participa = false;
let secuencia = 0;

// conectar abre una conexión por usuario virtual y la conserva durante toda la venta
function conectar() {
  if (!conectado) {
    cliente.connect(DIRECCION, { plaintext: true, timeout: '10s' });
    conectado = true;
  }
}

// clasificar separa lo que el negocio espera de las fallas; "invalida" es un error de la propia prueba, como un token vencido
function clasificar(respuesta) {
  switch (respuesta.status) {
    case grpc.StatusOK:
      return 'lograda';
    case grpc.StatusFailedPrecondition:
      return 'ocupado';
    case grpc.StatusResourceExhausted:
      return 'saturacion';
    case grpc.StatusUnavailable:
      // La fachada rechaza el exceso con UNAVAILABLE y el motivo "overflow"
      return String(respuesta.error && respuesta.error.message).includes('overflow') ? 'saturacion' : 'error';
    case grpc.StatusDeadlineExceeded:
    case grpc.StatusInternal:
    case grpc.StatusUnknown:
    case grpc.StatusAborted:
    case grpc.StatusCanceled:
      return 'error';
    default:
      return 'invalida';
  }
}

// llamar hace una llamada y, solo si falló la técnica, la repite con la misma petición: la clave idempotente no cambia
function llamar(metodo, peticion, correlacion, medir, intentos = INTENTOS) {
  // En setup el número de usuario es 0; los usuarios virtuales empiezan en 1
  const identidad = identidades[exec.vu.idInTest % identidades.length];
  const parametros = {
    metadata: { authorization: `Bearer ${identidad.token}`, 'x-correlation-id': correlacion },
    timeout: PLAZO,
    tags: { metodo: metodo.split('/')[1] },
  };
  for (let intento = 1; ; intento++) {
    const inicio = Date.now();
    const respuesta = cliente.invoke(`ticketera.v1.${metodo}`, peticion, parametros);
    const resultado = clasificar(respuesta);
    if (medir) medir(resultado, Date.now() - inicio);

    if (resultado === 'saturacion') rechazosPorSaturacion.add(1);
    if (resultado === 'error') erroresTecnicos.add(1);
    if (resultado === 'invalida') respuestasInvalidas.add(1);
    if (resultado === 'error' || resultado === 'invalida') {
      console.error(`${metodo} ${correlacion}: estado ${respuesta.status} ${respuesta.error && respuesta.error.message}`);
    }
    const repetible = resultado === 'saturacion' || resultado === 'error';
    if (!repetible || intento === intentos) return { resultado, mensaje: respuesta.message };

    // Espera creciente y al azar, para que los reintentos de 500 usuarios no lleguen juntos
    reintentos.add(1);
    sleep(Math.random() * 0.2 * 2 ** intento);
  }
}

function medirReserva(resultado, ms) {
  const valida = resultado === 'lograda' || resultado === 'ocupado';
  if (resultado !== 'invalida') reservarSinRespuestaValida.add(!valida);
  if (valida) reservarMs.add(ms);
  if (resultado === 'lograda') reservaLogradaMs.add(ms);
  else if (resultado === 'ocupado') asientoOcupadoMs.add(ms);
  else if (resultado !== 'invalida') reservaFallidaMs.add(ms);
}

function mirarMapa(correlacion) {
  return llamar('InventarioService/ObtenerDisponibilidad', { evento_id: EVENTO }, correlacion,
    (resultado, ms) => resultado === 'lograda' && mapaMs.add(ms));
}

// comprar sigue el camino real de una reserva: crea la orden y la consulta hasta que la Saga termina
function comprar(reservaId, correlacion) {
  const inicio = Date.now();
  const creada = llamar('OrdenesService/CrearOrden', { reserva_id: reservaId, clave_idempotencia: correlacion }, correlacion,
    (resultado, ms) => resultado === 'lograda' && crearOrdenMs.add(ms), INTENTOS_COMPRA);
  if (creada.resultado !== 'lograda') {
    comprasNoCompletadas.add(1, { motivo: 'CREAR_ORDEN' });
    return;
  }
  const ordenId = creada.mensaje.orden.ordenId;
  while (Date.now() - inicio < COMPRA_MAXIMA_S * 1000) {
    sleep(0.8 + Math.random() * 0.4);
    const consulta = llamar('OrdenesService/ConsultarOrden', { orden_id: ordenId }, correlacion);
    const estado = consulta.resultado === 'lograda' ? consulta.mensaje.orden.estado : null;
    if (FINALES.includes(estado)) {
      if (estado === 'ESTADO_ORDEN_COMPLETADA') {
        comprasCompletadas.add(1);
        compraMs.add(Date.now() - inicio);
      } else {
        comprasNoCompletadas.add(1, { motivo: estado });
      }
      return;
    }
  }
  comprasNoCompletadas.add(1, { motivo: 'SIN_TERMINAR' });
}

// setup lee el mapa una sola vez: los asientos salen del contrato público y el palco es la zona más pequeña
export function setup() {
  conectar();
  const mapa = mirarMapa(`${CORRIDA}-mapa`);
  cliente.close();
  if (mapa.resultado !== 'lograda') exec.test.abort('no se pudo leer el mapa de asientos');
  const zonas = {};
  for (const a of mapa.mensaje.asientos) (zonas[a.zonaId] = zonas[a.zonaId] || []).push(a.asientoId);
  const porTamano = Object.values(zonas).sort((a, b) => a.length - b.length);
  return { palco: porTamano[0], todos: porTamano.flat(), inicio: Date.now() };
}

export default function (asientos) {
  const apertura = exec.scenario.startTime + SUBIDA_S * 1000;
  const cierre = apertura + SOSTENIDO_S * 1000;
  conectar();

  if (Date.now() < apertura) {
    mirarMapa(`${CORRIDA}-${exec.vu.idInTest}-entrada`);
    const espera = (apertura - Date.now()) / 1000;
    if (espera > 0) sleep(espera);
    return;
  }
  if (Date.now() >= cierre) {
    sleep(1);
    return;
  }
  if (!participa) {
    participa = true;
    usuariosEnVenta.add(1);
  }

  // Cada intento lógico tiene su propio request_id; los reintentos del mismo intento lo repiten
  secuencia += 1;
  const intento = `${CORRIDA}-${exec.vu.idInTest}-${secuencia}`;
  if (Math.random() < PROPORCION_MAPA) {
    mirarMapa(intento);
  } else {
    const donde = Math.random() < PROPORCION_PALCO ? asientos.palco : asientos.todos;
    const asiento = donde[Math.floor(Math.random() * donde.length)];
    const reserva = llamar('InventarioService/ReservarAsiento',
      { evento_id: EVENTO, asiento_id: asiento, request_id: intento }, intento, medirReserva);
    if (reserva.resultado === 'lograda') {
      reservasLogradas.add(1);
      comprar(reserva.mensaje.reservaId, intento);
    } else if (reserva.resultado === 'ocupado') {
      asientosOcupados.add(1);
    }
  }
  sleep(PAUSA_MEDIA_S * (0.5 + Math.random()));
}

// handleSummary deja los números completos en un archivo; el reporte y el veredicto los arma reporte.py
export function handleSummary(datos) {
  if (!datos.setup_data) return {}; // la prueba no llegó a empezar
  const apertura = datos.setup_data.inicio / 1000 + SUBIDA_S;
  const salida = {
    corrida: CORRIDA, vus: VUS, sostenido_s: SOSTENIDO_S, apertura,
    objetivo_p95_ms: OBJETIVO_P95_MS, objetivo_p95_logradas_ms: OBJETIVO_P95_LOGRADAS_MS, metricas: {},
  };
  for (const [nombre, metrica] of Object.entries(datos.metrics)) {
    salida.metricas[nombre] = { ...metrica.values, umbrales: metrica.thresholds };
  }
  return { [__ENV.RESUMEN]: JSON.stringify(salida, null, 2) };
}
