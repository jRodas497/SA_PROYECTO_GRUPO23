// Package correlacion maneja el id de correlación de la Fase 1: llega en la metadata x-correlation-id, viaja en el
// contexto, se guarda en la Outbox y sale en el header de Kafka del mismo nombre.
package correlacion

import (
	"context"
	"regexp"

	"github.com/google/uuid"
)

// Clave es el nombre de la metadata gRPC y del header de Kafka.
const Clave = "x-correlation-id"

// formato es el mismo de la Fase 1. Deja fuera espacios y saltos de línea, que permitirían inyectar líneas falsas
// en los logs.
var formato = regexp.MustCompile(`^[A-Za-z0-9_:-]{1,64}$`)

// Valido dice si el id cumple el formato.
func Valido(id string) bool {
	return formato.MatchString(id)
}

// AceptarONuevo devuelve el id si es válido; si no, genera uno nuevo.
func AceptarONuevo(id string) string {
	if Valido(id) {
		return id
	}
	return uuid.NewString()
}

type claveDeContexto struct{}

// Con guarda el id en el contexto.
func Con(ctx context.Context, id string) context.Context {
	return context.WithValue(ctx, claveDeContexto{}, id)
}

// De devuelve el id del contexto, o "" si no tiene.
func De(ctx context.Context) string {
	id, _ := ctx.Value(claveDeContexto{}).(string)
	return id
}
