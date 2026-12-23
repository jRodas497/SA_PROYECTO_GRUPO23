import qrcode from "qrcode-generator";
import { useMemo } from "react";

/** Dibuja el QR en el teléfono: el código no sale de la página hacia ningún servicio de imágenes */
export function Qr({ texto }: { texto: string }) {
  const { lado, trazo } = useMemo(() => {
    const qr = qrcode(0, "M");
    qr.addData(texto);
    qr.make();
    const n = qr.getModuleCount();
    let d = "";
    for (let y = 0; y < n; y++) for (let x = 0; x < n; x++) if (qr.isDark(y, x)) d += `M${x + 4} ${y + 4}h1v1h-1z`;
    return { lado: n + 8, trazo: d };
  }, [texto]);
  return (
    <svg className="qr" viewBox={`0 0 ${lado} ${lado}`} role="img" aria-label="Código QR del boleto" shapeRendering="crispEdges">
      <path fill="#fff" d={`M0 0h${lado}v${lado}H0z`} />
      <path fill="#000" d={trazo} />
    </svg>
  );
}
