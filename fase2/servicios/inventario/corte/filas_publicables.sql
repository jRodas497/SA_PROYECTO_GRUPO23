-- Se corre en la base que publica: espera a que no queden filas publicables en la outbox

-- Máximo de intentos del publicador, el mismo de su configuración
\getenv maximo_intentos TICKETERA_EVENTOS_MAXIMO_INTENTOS
\if :{?maximo_intentos}
\else
    \set maximo_intentos 20
\endif

-- Segundos que se espera antes de darse por vencido
\getenv espera_maxima_s CORTE_ESPERA_MAXIMA_S
\if :{?espera_maxima_s}
\else
    \set espera_maxima_s 300
\endif

SELECT set_config('corte.maximo_intentos', :'maximo_intentos', false) AS intentos,
       set_config('corte.espera_maxima_s', :'espera_maxima_s', false) AS espera \gset

-- Revisa cada segundo; las filas abandonadas por un error permanente no cuentan
DO $$
DECLARE
    limite    timestamptz := clock_timestamp() + make_interval(secs => current_setting('corte.espera_maxima_s')::int);
    pendientes bigint;
BEGIN
    LOOP
        SELECT count(*) INTO pendientes FROM inventario.outbox
        WHERE publicado_en IS NULL
          AND (intentos < current_setting('corte.maximo_intentos')::int
               OR ultimo_error IS NULL OR ultimo_error NOT LIKE 'Error permanente: %');
        EXIT WHEN pendientes = 0;
        IF clock_timestamp() >= limite THEN
            RAISE EXCEPTION 'quedan % filas publicables en inventario.outbox', pendientes;
        END IF;
        PERFORM pg_sleep(1);
    END LOOP;
END
$$;

\echo 'no quedan filas publicables en inventario.outbox'
