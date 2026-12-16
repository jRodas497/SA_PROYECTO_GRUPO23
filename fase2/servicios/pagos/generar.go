// Package pagos es la raíz del servicio de Pagos de la Fase 2. El código del servicio vive en internal/ y el
// binario en cmd/pagos.
//
// El código gRPC generado se versiona en gen/ticketerav1, para compilar sin buf. Si cambia pagos.proto o
// comun.proto, se regenera con `go generate ./...` y se versiona el resultado.
package pagos

//go:generate go run github.com/bufbuild/buf/cmd/buf@v1.76.0 generate ../../proto --template buf.gen.yaml --path ../../proto/pagos.proto --path ../../proto/comun.proto
