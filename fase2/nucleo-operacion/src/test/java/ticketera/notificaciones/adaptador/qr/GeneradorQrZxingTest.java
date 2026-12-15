package ticketera.notificaciones.adaptador.qr;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.google.zxing.BinaryBitmap;
import com.google.zxing.DecodeHintType;
import com.google.zxing.RGBLuminanceSource;
import com.google.zxing.common.HybridBinarizer;
import com.google.zxing.qrcode.QRCodeReader;
import java.util.Arrays;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import ticketera.notificaciones.dominio.Boleto;

/** Comprueba que el SVG generado es un código QR que un lector convierte de vuelta en el texto original */
class GeneradorQrZxingTest {

    @Test
    void elSvgSeLeeComoElContenidoOriginal() throws Exception {
        String contenido = Boleto.codigoPara(UUID.randomUUID(), "abcdefghijklmnopqrstuv");

        String svg = new GeneradorQrZxing().svg(contenido);

        assertEquals(contenido, leer(svg));
    }

    /** leer dibuja los módulos del SVG en una imagen en memoria, ampliada, y la decodifica */
    private static String leer(String svg) throws Exception {
        Matcher caja = Pattern.compile("viewBox=\"0 0 (\\d+) (\\d+)\"").matcher(svg);
        caja.find();
        int escala = 4;
        int lado = Integer.parseInt(caja.group(1)) * escala;
        int[] pixeles = new int[lado * lado];
        Arrays.fill(pixeles, 0xFFFFFF);
        Matcher modulo = Pattern.compile("M(\\d+) (\\d+)h1v1h-1z").matcher(svg);
        while (modulo.find()) {
            int x = Integer.parseInt(modulo.group(1)) * escala;
            int y = Integer.parseInt(modulo.group(2)) * escala;
            for (int dy = 0; dy < escala; dy++) {
                Arrays.fill(pixeles, (y + dy) * lado + x, (y + dy) * lado + x + escala, 0);
            }
        }
        var imagen = new BinaryBitmap(new HybridBinarizer(new RGBLuminanceSource(lado, lado, pixeles)));
        return new QRCodeReader().decode(imagen, Map.of(DecodeHintType.PURE_BARCODE, true)).getText();
    }
}
