package ticketera.notificaciones.aplicacion.puertos;

/** Dibuja el código QR de un texto */
public interface GeneradorQr {

    /** Devuelve la imagen en formato SVG */
    String svg(String contenido);
}
