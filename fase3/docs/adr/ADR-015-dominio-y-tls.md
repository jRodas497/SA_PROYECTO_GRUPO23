# ADR-015: Dominio público y certificados TLS

- **Estado:** propuesto por Plataforma (T09, T14, T16). Ensayado en un clúster local con un servidor ACME de pruebas; falta la emisión real en GCP (T15).
- **Fecha:** 2026-12-23
- **Relacionado:** ADR-016 (borde), [`plataforma-gcp.md`](../plataforma-gcp.md) §5, [`borde/README.md`](../../infra/borde/README.md), [`plataforma-iac.md`](../plataforma-iac.md).

## Contexto

El celular compra sin VPN, así que el sitio y el inicio de sesión necesitan una URL pública con HTTPS y un certificado que el navegador acepte sin avisos. El enunciado pide certificados válidos y que nada se compre sin aprobación del equipo. En la calificación, una de las fallas es borrar el Secret del certificado.

Hay dos nombres que publicar: el sitio, con la fachada Envoy, y Keycloak, que emite los tokens. El emisor de los tokens (`iss`) tiene que ser la misma URL pública que valida cada servicio.

La IP del borde es estática (T10), así que no cambia al apagar y encender. Solo cambia si se destruye y se vuelve a crear.

## Alternativas

**Dominio**

| | **sslip.io sobre la IP del borde** | nip.io | Dominio propio con Cloud DNS |
|---|---|---|---|
| Costo | Ninguno | Ninguno | El registro del dominio y la zona de Cloud DNS: hay que comprarlos |
| Preparación | Ninguna: `ticketera.<ip-con-guiones>.sslip.io` resuelve a la IP | Igual | Registrar, delegar y crear los registros |
| Registros TXT (reto DNS-01) | No | No | Sí |
| Datos personales | Ninguno | Ninguno | Los del titular del dominio |
| Si la IP cambia | Cambia el nombre | Cambia el nombre | Se edita un registro |

**Certificado**

| | **cert-manager con Let's Encrypt, reto HTTP-01** | Certificado administrado por Google | Autoridad propia o autofirmado |
|---|---|---|---|
| El navegador lo acepta | Sí | Sí | No, salvo instalar la autoridad en cada celular |
| Dónde termina el TLS | En Traefik, dentro del clúster | En el balanceador de aplicaciones de Google, que es otro tipo de balanceador (ADR-016) | En Traefik |
| Diagnóstico | `kubectl describe` de Certificate, Order y Challenge | Consola de GCP | `kubectl` |
| Renovación | Automática | Automática | A mano |

## Decisión

**sslip.io con la IP estática del borde, y cert-manager con Let's Encrypt por el reto HTTP-01.**

- **Nombres:** `ticketera.<dominio>` para el cliente web y la fachada, y `auth.<dominio>` para Keycloak. `<dominio>` es la salida `dominio` de Terraform (`<ip-del-borde-con-guiones>.sslip.io`). Ansible la usa en el borde, en `KC_HOSTNAME` de Keycloak y en el emisor que validan los servicios (`plataforma-direcciones`), así que los tres no pueden diferir.
- **Un solo certificado con los dos nombres** (`ticketera-tls` en `borde`), como certificado por defecto de Traefik. Es un solo Secret que respaldar y diagnosticar.
- **HTTP-01 por el puerto 80.** sslip.io no deja crear registros TXT, así que DNS-01 no es posible y tampoco hay certificados comodín. El 80 queda abierto solo para el reto y para redirigir a HTTPS. El reto tiene su propio Ingress, que nunca pasa por la redirección.
- **Staging antes de producción.** Los ensayos usan el emisor de *staging* de Let's Encrypt, que tiene límites mucho más altos, y se cambia a producción cuando toda la cadena funciona.
- **Respaldo del certificado real** con [`respaldo-tls.sh`](../../infra/borde/respaldo-tls.sh). Queda fuera de Git y con permisos 0600, porque lleva la llave privada. Es el plan B si Let's Encrypt no puede emitir.
- **Cuenta ACME sin correo:** no hay datos personales en el clúster.

## Consecuencias

- **Positivas:** ningún costo ni registro; la URL existe apenas existe la IP; el certificado se renueva solo; un Secret borrado se recupera sin intervención (cert-manager pide otro) o con el respaldo.
- **Límite de Let's Encrypt:** 5 certificados seguidos para el mismo conjunto de nombres; después se recupera 1 cada 34 horas. Cada Secret borrado en producción gasta uno. Por eso los ensayos van contra *staging* y existe el respaldo.
- **Dependencia de terceros:** si sslip.io no responde, el nombre no resuelve. El plan B es nip.io con el mismo formato: `ansible-playbook borde.yml -e dominio=<ip-con-guiones>.nip.io` y después `dependencias.yml --tags direcciones,keycloak` con el mismo dominio. Eso gasta un certificado nuevo y el cliente web debe usar la URL nueva.
- **El nombre lleva la IP.** Si se destruye y se recrea la IP del borde, cambian el dominio, el emisor de los tokens y la redirección de Keycloak. Se corrigen volviendo a ejecutar `dependencias.yml` y `borde.yml`, que leen la salida `dominio`.
- **La IP queda en los registros públicos de certificados** (Certificate Transparency). No es un secreto: es la IP del sitio.

## Verificación

- **Ensayo local (21/12/2026)** en kind con Pebble, el servidor ACME de pruebas de Let's Encrypt. Se emitió el certificado con el reto HTTP-01 real. Con el Secret borrado, a los 21 s había certificado nuevo, y con el servidor ACME caído el respaldo devolvió el mismo certificado. La tabla completa está en [`borde/README.md`](../../infra/borde/README.md#pruebas).
- **Falta en GCP (T15):** la emisión con Let's Encrypt real, el borrado del Secret con el emisor de producción y la URL desde un celular sin VPN.
