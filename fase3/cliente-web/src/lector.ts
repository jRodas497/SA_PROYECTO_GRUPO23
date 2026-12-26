/** Lee códigos QR de la cámara. Usa BarcodeDetector del sistema si existe (Android) y si no, jsQR (iPhone y escritorio) */

type Detector = (video: HTMLVideoElement) => Promise<string | null>;

interface DetectorNativo {
  detect(fuente: CanvasImageSource): Promise<{ rawValue: string }[]>;
}
interface ClaseDetectorNativo {
  new (opciones: { formats: string[] }): DetectorNativo;
  getSupportedFormats(): Promise<string[]>;
}

async function crearDetector(): Promise<Detector> {
  const Nativo = (globalThis as { BarcodeDetector?: ClaseDetectorNativo }).BarcodeDetector;
  if (Nativo && (await Nativo.getSupportedFormats().catch(() => [] as string[])).includes("qr_code")) {
    const nativo = new Nativo({ formats: ["qr_code"] });
    return async (video) => (await nativo.detect(video))[0]?.rawValue ?? null;
  }
  const { default: jsQR } = await import("jsqr");
  const lienzo = document.createElement("canvas");
  const contexto = lienzo.getContext("2d", { willReadFrequently: true });
  return async (video) => {
    // 640 px de ancho bastan para un QR de boleto y mantienen fluido un teléfono modesto
    const escala = Math.min(1, 640 / video.videoWidth);
    lienzo.width = Math.round(video.videoWidth * escala);
    lienzo.height = Math.round(video.videoHeight * escala);
    if (!contexto || !lienzo.width) return null;
    contexto.drawImage(video, 0, 0, lienzo.width, lienzo.height);
    const { data, width, height } = contexto.getImageData(0, 0, lienzo.width, lienzo.height);
    return jsQR(data, width, height, { inversionAttempts: "dontInvert" })?.data || null;
  };
}

/** Abre la cámara trasera y resuelve con el primer QR que lee. Al abortar, apaga la cámara */
export async function leerQr(video: HTMLVideoElement, signal: AbortSignal): Promise<string> {
  const camara = await navigator.mediaDevices.getUserMedia({
    audio: false,
    video: { facingMode: { ideal: "environment" }, width: { ideal: 1280 } },
  });
  try {
    signal.throwIfAborted();
    video.srcObject = camara;
    await video.play();
    const detectar = await crearDetector();
    for (;;) {
      signal.throwIfAborted();
      if (video.readyState >= video.HAVE_CURRENT_DATA) {
        const texto = await detectar(video).catch(() => null);
        signal.throwIfAborted();
        if (texto) return texto;
      }
      await new Promise((listo) => setTimeout(listo, 120));
    }
  } finally {
    for (const pista of camara.getTracks()) pista.stop();
    if (video.srcObject === camara) video.srcObject = null;
  }
}

export function mensajeDeCamara(falla: unknown): string {
  const nombre = falla instanceof DOMException ? falla.name : "";
  if (nombre === "NotAllowedError") return "El navegador no tiene permiso para usar la cámara. Actívalo en los ajustes del sitio o escribe el código.";
  if (nombre === "NotFoundError") return "Este dispositivo no tiene cámara. Escribe el código del boleto.";
  return "No se pudo abrir la cámara. Cierra otras aplicaciones que la usen o escribe el código.";
}
