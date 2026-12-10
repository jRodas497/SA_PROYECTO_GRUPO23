package ticketera.notificaciones.adaptador.qr;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.EncodeHintType;
import com.google.zxing.WriterException;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel;
import java.util.Map;
import ticketera.notificaciones.aplicacion.puertos.GeneradorQr;

/** Genera el código QR con ZXing como SVG, sin depender de bibliotecas gráficas */
public class GeneradorQrZxing implements GeneradorQr {

    /** MARGEN es la zona en blanco alrededor del código, en módulos, que pide el estándar */
    private static final int MARGEN = 4;

    @Override
    public String svg(String contenido) {
        BitMatrix matriz;
        try {
            // Con tamaño 0 la matriz sale a un píxel por módulo; el SVG se escala sin perder nitidez
            matriz = new QRCodeWriter().encode(contenido, BarcodeFormat.QR_CODE, 0, 0,
                    Map.of(EncodeHintType.MARGIN, MARGEN, EncodeHintType.ERROR_CORRECTION, ErrorCorrectionLevel.M));
        } catch (WriterException e) {
            throw new IllegalStateException("no se pudo generar el código QR", e);
        }
        StringBuilder trazo = new StringBuilder();
        for (int y = 0; y < matriz.getHeight(); y++) {
            for (int x = 0; x < matriz.getWidth(); x++) {
                if (matriz.get(x, y)) {
                    trazo.append('M').append(x).append(' ').append(y).append("h1v1h-1z");
                }
            }
        }
        return "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 " + matriz.getWidth() + " " + matriz.getHeight()
                + "\" shape-rendering=\"crispEdges\"><rect width=\"100%\" height=\"100%\" fill=\"#fff\"/>"
                + "<path fill=\"#000\" d=\"" + trazo + "\"/></svg>";
    }
}
