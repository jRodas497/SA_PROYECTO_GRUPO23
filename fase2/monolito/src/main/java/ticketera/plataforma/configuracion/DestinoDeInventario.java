package ticketera.plataforma.configuracion;

import org.springframework.core.env.Environment;

/** DestinoDeInventario dice si Inventario se atiende en este proceso o en el servicio aparte */
public enum DestinoDeInventario {
    EN_PROCESO("en-proceso"),
    GRPC("grpc");

    /** PROPIEDAD es el nombre de la propiedad que elige el destino */
    public static final String PROPIEDAD = "ticketera.inventario.destino";

    private final String valor;

    /** DestinoDeInventario recibe el texto con que se escribe en la configuración */
    DestinoDeInventario(String valor) {
        this.valor = valor;
    }

    /** valor devuelve el texto con que se escribe en la configuración */
    public String valor() {
        return valor;
    }

    /** de lee la propiedad, usa en-proceso si no existe y rechaza cualquier otro texto */
    public static DestinoDeInventario de(Environment entorno) {
        String recibido = entorno.getProperty(PROPIEDAD, EN_PROCESO.valor);
        for (DestinoDeInventario destino : values()) {
            if (destino.valor.equals(recibido)) {
                return destino;
            }
        }
        throw new DestinoDeInventarioInvalidoException(recibido);
    }
}
