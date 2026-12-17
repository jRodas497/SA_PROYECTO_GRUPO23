// Package kafka publica los eventos de la Outbox en Kafka, en Avro y con el formato de Confluent, igual que
// ProductorKafkaAvro de la Fase 1. Los consumidores del monolito no distinguen quién los publicó.
package kafka

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net/url"
	"slices"
	"strings"
	"sync"

	"github.com/twmb/avro"
	"github.com/twmb/franz-go/pkg/sr"

	"ticketera/pagos/internal/relay"
)

// ultimaVersion pide a Schema Registry el esquema vigente del sujeto.
const ultimaVersion = -1

// esquemasAvro convierte eventos con el último esquema registrado en <tópico>-value (TopicNameStrategy). Nunca
// registra esquemas: eso lo hace el despliegue de la plataforma.
type esquemasAvro struct {
	registro *sr.Client

	mu        sync.Mutex
	porTopico map[string]*esquema
}

type esquema struct {
	id    int
	avro  *avro.Schema
	forma *avro.SchemaNode
}

func nuevosEsquemas(registroURL string) (*esquemasAvro, error) {
	u, err := url.Parse(registroURL)
	if err != nil || (u.Scheme != "http" && u.Scheme != "https") || u.Host == "" {
		return nil, fmt.Errorf("la URL de Schema Registry no es válida: %q", registroURL)
	}
	cliente, err := sr.NewClient(sr.URLs(strings.TrimSuffix(registroURL, "/")))
	if err != nil {
		return nil, err
	}
	return &esquemasAvro{registro: cliente, porTopico: map[string]*esquema{}}, nil
}

// convertir devuelve el byte mágico, el id del esquema y los datos en Avro. Si el contenido no cabe en el esquema, el
// error es *relay.ErrorDeContenido; las fallas del registro son transitorias.
func (e *esquemasAvro) convertir(ctx context.Context, evento relay.Evento) ([]byte, error) {
	esquema, err := e.del(ctx, evento.Topico)
	if err != nil {
		return nil, err
	}
	if esquema.forma.Type != "record" || esquema.forma.Name != evento.Tipo {
		return nil, contenido("El tópico %s no corresponde al evento %s", evento.Topico, evento.Tipo)
	}
	datos, err := leer(evento.Contenido, esquema.forma.Fields)
	if err != nil {
		return nil, err
	}
	encabezado, err := new(sr.ConfluentHeader).AppendEncode(nil, esquema.id, nil)
	if err != nil {
		return nil, err
	}
	valor, err := esquema.avro.AppendEncode(encabezado, datos)
	if err != nil {
		return nil, contenido("No se pudo convertir a Avro: %v", err)
	}
	return valor, nil
}

// del devuelve el esquema del tópico. Se consulta una vez y se guarda hasta que el proceso termine, como en la Fase 1.
func (e *esquemasAvro) del(ctx context.Context, topico string) (*esquema, error) {
	e.mu.Lock()
	defer e.mu.Unlock()
	if guardado, hay := e.porTopico[topico]; hay {
		return guardado, nil
	}
	sujeto := topico + "-value"
	registrado, err := e.registro.SchemaByVersion(ctx, sujeto, ultimaVersion)
	if err != nil {
		return nil, fmt.Errorf("leer el esquema %s de Schema Registry: %w", sujeto, err)
	}
	interpretado, err := avro.Parse(registrado.Schema.Schema)
	if err != nil {
		return nil, fmt.Errorf("el esquema %s registrado no es válido: %w", sujeto, err)
	}
	nuevo := &esquema{id: registrado.ID, avro: interpretado, forma: interpretado.Root()}
	e.porTopico[topico] = nuevo
	return nuevo, nil
}

// leer valida el JSON campo por campo con las reglas de ConversorDeEventos: no adivina ni convierte entre tipos, y los
// errores nombran el campo sin repetir su valor.
func leer(texto []byte, campos []avro.SchemaField) (map[string]any, error) {
	lector := json.NewDecoder(bytes.NewReader(texto))
	lector.UseNumber()
	var objeto map[string]any
	if err := lector.Decode(&objeto); err != nil || objeto == nil {
		return nil, contenido("El contenido no es un objeto JSON")
	}
	if _, err := lector.Token(); err != io.EOF {
		return nil, contenido("El contenido no es un objeto JSON")
	}
	datos := make(map[string]any, len(campos))
	for _, campo := range campos {
		valor := objeto[campo.Name]
		if valor == nil {
			if campo.HasDefault {
				continue // la librería escribe el valor por defecto
			}
			return nil, contenido("Falta el campo %s", campo.Name)
		}
		convertido, err := convertirCampo(campo, valor)
		if err != nil {
			return nil, err
		}
		datos[campo.Name] = convertido
	}
	return datos, nil
}

func convertirCampo(campo avro.SchemaField, valor any) (any, error) {
	switch campo.Type.Type {
	case "string":
		if texto, ok := valor.(string); ok {
			return texto, nil
		}
		return nil, contenido("El campo %s debe ser texto", campo.Name)
	case "long":
		if numero, ok := valor.(json.Number); ok {
			if entero, err := numero.Int64(); err == nil {
				return entero, nil
			}
		}
		return nil, contenido("El campo %s debe ser un entero de 64 bits", campo.Name)
	case "enum":
		if texto, ok := valor.(string); ok && slices.Contains(campo.Type.Symbols, texto) {
			return texto, nil
		}
		return nil, contenido("El campo %s debe ser uno de %v", campo.Name, campo.Type.Symbols)
	}
	return nil, contenido("El campo %s usa un tipo no soportado", campo.Name)
}

func contenido(formato string, args ...any) *relay.ErrorDeContenido {
	return &relay.ErrorDeContenido{Motivo: fmt.Sprintf(formato, args...)}
}
