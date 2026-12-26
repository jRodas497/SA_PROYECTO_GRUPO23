// Carga variable sobre Pagos: entre unas 8 y 32 iteraciones por segundo, con un ciclo lento y ruido. Cada iteración cobra una
// orden nueva, y algunas además consultan o piden un pago que no existe (NOT_FOUND es una respuesta de negocio, no un error).
import grpc from 'k6/net/grpc';

const minutos = Number(__ENV.MINUTOS);
const cliente = new grpc.Client();
cliente.load(['/proto'], 'pagos.proto');

// Generador con semilla: dos corridas usan la misma carga
let estado = Number(__ENV.SEMILLA || 23);
const azar = () => (estado = (estado * 48271) % 2147483647) / 2147483647;
const objetivo = (minuto) => Math.round(20 + 8 * Math.sin((2 * Math.PI * minuto) / 14) + 8 * (azar() - 0.5));

export const options = {
  // Sin caché: después de un despliegue, Pagos está en otra dirección
  dns: { ttl: '0', select: 'random' },
  scenarios: {
    compras: {
      executor: 'ramping-arrival-rate', startRate: 20, timeUnit: '1s', preAllocatedVUs: 40, maxVUs: 80,
      stages: Array.from({ length: minutos * 2 }, (_, i) => ({ target: objetivo(i / 2), duration: '30s' })),
    },
  },
  summaryTrendStats: ['p(50)', 'p(95)', 'p(99)'],
};

const uuid = () => 'xxxxxxxx-xxxx-4xxx-8xxx-xxxxxxxxxxxx'.replace(/x/g, () => Math.floor(Math.random() * 16).toString(16));

export default function () {
  if (__ITER === 0) cliente.connect('pagos:9090', { plaintext: true });
  const llamar = (metodo, cuerpo) => cliente.invoke('ticketera.v1.PagosService/' + metodo, cuerpo, { timeout: '5s' });
  const orden = uuid();
  llamar('CobrarOrden', { orden_id: orden, reserva_id: uuid(), monto: { centavos: 45000, moneda: 'GTQ' } });
  if (Math.random() < 0.5) llamar('ConsultarPago', { orden_id: orden });
  if (Math.random() < 0.05) llamar('ConsultarPago', { orden_id: uuid() });
}
