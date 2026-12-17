package postgres

import (
	"errors"
	"fmt"
	"io"
	"net"
	"strings"

	"github.com/jackc/pgx/v5/pgconn"

	"ticketera/pagos/internal/aplicacion"
)

// traducir marca con ErrBaseNoDisponible los errores de conexión y conserva la causa. Los demás pasan igual; entre
// ellos, el plazo vencido del llamador, que el pool devuelve como context.DeadlineExceeded.
func traducir(err error) error {
	if err == nil || !esDeConexion(err) {
		return err
	}
	return fmt.Errorf("%w: %w", aplicacion.ErrBaseNoDisponible, err)
}

func esDeConexion(err error) bool {
	var conexion *pgconn.ConnectError
	var red *net.OpError
	if errors.As(err, &conexion) || errors.As(err, &red) || errors.Is(err, io.EOF) ||
		errors.Is(err, io.ErrUnexpectedEOF) || errors.Is(err, net.ErrClosed) {
		return true
	}
	var pg *pgconn.PgError
	if !errors.As(err, &pg) {
		return false
	}
	switch pg.Code {
	case "57P01", "57P02", "57P03", // PostgreSQL se apaga, se cayó o todavía está arrancando
		"53300": // demasiadas conexiones
		return true
	}
	return strings.HasPrefix(pg.Code, "08") // excepciones de conexión
}
