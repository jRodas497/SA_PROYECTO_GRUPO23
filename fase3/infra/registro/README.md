# Acceso al registro de imágenes (T12)

Scripts para publicar y descargar imágenes de Artifact Registry sin llaves de cuentas de servicio. Diseño completo, pasos y permisos: [registro-iam-y-costos.md](../../docs/registro-iam-y-costos.md).

| Archivo | Dónde corre | Qué hace |
|---|---|---|
| [`token-registro.sh`](token-registro.sh) | Pod agente de Jenkins (`ci/agente`), en un contenedor con `sh` y `curl` | Cambia el token proyectado de Kubernetes por un token de `t23-jenkins` de 30 minutos (STS e IAM Credentials) y lo imprime para `docker login` |
| [`credenciales-gcp`](credenciales-gcp) | Cada nodo, lo ejecuta el kubelet | Plugin de credenciales: entrega al kubelet el token de la cuenta de la VM (`t23-nodos`, solo lectura). Lo instala el rol `registro` de Ansible |
| [`pruebas/`](pruebas) | Local | Pruebas de los dos scripts contra servidores falsos en `127.0.0.1` |

## Uso en el pipeline

```bash
AUDIENCIA=<terraform output audiencia_jenkins> CUENTA_SERVICIO=<terraform output cuenta_jenkins> \
  fase3/infra/registro/token-registro.sh |
  docker login us-central1-docker.pkg.dev -u oauth2accesstoken --password-stdin
```

Variables opcionales:
- `TOKEN_K8S`: archivo del token proyectado. Por defecto `/var/run/secrets/gcp/token`.
- `DURACION`: vida del token. Por defecto `1800s`.

## Pruebas

```bash
fase3/infra/registro/probar.sh
```

Necesita `python3` y `curl`; `shellcheck` es opcional. No usa credenciales ni sale a internet. También se probaron con Python 3.12 y `dash`, que son los de Ubuntu 24.04.
