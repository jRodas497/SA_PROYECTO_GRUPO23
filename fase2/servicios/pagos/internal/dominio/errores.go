package dominio

import (
	"errors"
	"fmt"
)

// Razon es la causa estable de un error de Pagos. La capa gRPC la pone en el ErrorInfo (dominio ticketera.v1),
// así que los textos no cambian: el orquestador decide con ellos si reintenta.
type Razon string

const (
	// ArgumentoInvalido: falta un dato o no tiene el formato esperado. No se reintenta.
	ArgumentoInvalido Razon = "ARGUMENTO_INVALIDO"
	// TransicionInvalida: un cambio de estado que el dominio no permite; indica un error de programación o datos
	// corruptos, por eso sale como INTERNAL.
	TransicionInvalida Razon = "TRANSICION_INVALIDA"
	// PagoNoEncontrado: la orden no tiene pago.
	PagoNoEncontrado Razon = "PAGO_NO_ENCONTRADO"
	// CobroDistinto: la orden ya tiene pago, pero la solicitud trae otra reserva u otro monto.
	CobroDistinto Razon = "COBRO_DISTINTO"
)

// Error es un error de negocio de Pagos con su razón.
type Error struct {
	Razon   Razon
	Mensaje string
}

func (e *Error) Error() string {
	return string(e.Razon) + ": " + e.Mensaje
}

// Fallo crea un error de negocio con un mensaje formateado.
func Fallo(razon Razon, formato string, args ...any) error {
	return &Error{Razon: razon, Mensaje: fmt.Sprintf(formato, args...)}
}

// RazonDe devuelve la razón si err es (o envuelve) un error de negocio de Pagos.
func RazonDe(err error) (Razon, bool) {
	var e *Error
	if errors.As(err, &e) {
		return e.Razon, true
	}
	return "", false
}
