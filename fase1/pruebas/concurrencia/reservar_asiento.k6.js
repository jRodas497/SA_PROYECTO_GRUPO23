// 200 solicitudes simultáneas y autenticadas de ReservarAsiento sobre el mismo asiento: exactamente una debe ganar.
// Se ejecuta con ejecutar.sh, que prepara el token y revisa la base de datos.
import grpc from 'k6/net/grpc';
import { sleep } from 'k6';
import { Counter } from 'k6/metrics';

const SOLICITUDES = Number(__ENV.SOLICITUDES || 200);
const DIRECCION = __ENV.GRPC_DIRECCION || '127.0.0.1:19090';

const exitosas = new Counter('reservas_exitosas');
const rechazadas = new Counter('rechazos_asiento_no_disponible');
const inesperadas = new Counter('respuestas_inesperadas');

const cliente = new grpc.Client();
cliente.load(['/proto'], 'inventario.proto');

export const options = {
  scenarios: {
    rafaga: { executor: 'per-vu-iterations', vus: SOLICITUDES, iterations: 1, maxDuration: '90s' },
  },
  thresholds: {
    reservas_exitosas: ['count==1'],
    rechazos_asiento_no_disponible: [`count==${SOLICITUDES - 1}`],
    respuestas_inesperadas: ['count==0'],
  },
};

// Todas las solicitudes esperan al mismo instante para salir juntas
export function setup() {
  return { salida: Date.now() + 5000 };
}

export default function (datos) {
  exitosas.add(0);
  rechazadas.add(0);
  inesperadas.add(0);
  cliente.connect(DIRECCION, { plaintext: true, timeout: '10s' });

  const espera = (datos.salida - Date.now()) / 1000;
  if (espera > 0) sleep(espera);

  // Cada solicitud lleva su propio request_id: si compartieran uno, la idempotencia respondería la misma reserva
  // y la prueba no mediría la competencia por el asiento
  const respuesta = cliente.invoke(
    'ticketera.v1.InventarioService/ReservarAsiento',
    { evento_id: __ENV.EVENTO_ID, asiento_id: __ENV.ASIENTO_ID, request_id: `${__ENV.CORRIDA}-${__VU}` },
    {
      metadata: { authorization: `Bearer ${__ENV.TOKEN}`, 'x-correlation-id': `${__ENV.CORRIDA}-${__VU}` },
      timeout: '30s',
    },
  );

  if (respuesta.status === grpc.StatusOK) {
    exitosas.add(1);
    console.log(`ganadora: solicitud ${__VU} reservaId=${respuesta.message.reservaId}`);
  } else if (respuesta.status === grpc.StatusFailedPrecondition) {
    rechazadas.add(1);
  } else {
    inesperadas.add(1);
    console.error(`solicitud ${__VU}: estado ${respuesta.status} ${respuesta.error && respuesta.error.message}`);
  }
  cliente.close();
}
