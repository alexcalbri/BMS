# Propietarios

Registro de desarrollos (urbanizaciones o proyectos), sus lotes y quienes son sus propietarios. Cada lote guarda su número, número de
registro, área en m², tipo de propiedad y estado, sus titulares vigentes (con porcentaje opcional), el historial de cambios de
titularidad y archivos adjuntos como escrituras y planos. Versión 0.4.0.

Los propietarios son clientes de **Clientes** (módulo base): aquí solo se guarda quién es titular de qué lote y desde/hasta cuándo.
Los datos de contacto no se duplican.

## Datos

Migración `migrations/V001__create_propietarios.sql` (registrada en `PropietariosServerModule.migrationPaths`):

| Tabla | Para qué |
| --- | --- |
| `propietarios_developments` | Desarrollos: nombre, ubicación, enlace de mapa, coordenadas, notas. Se archivan, no se borran. `import_key` único. |
| `propietarios_lots` | Lotes de un desarrollo (FK `RESTRICT`). Estado fijo: `disponible`, `reservado`, `vendido`, `en_construccion`, `construido`. Número de lote único por desarrollo (entre los no archivados). Índices por número de lote y de registro. |
| `propietarios_ownerships` | Titularidades: lote, cliente (FK a `customers`, `RESTRICT`), porcentaje opcional (>0 y ≤100), `starts_on`, `ends_on`, `ended_at`. Vigente = `ends_on` vacío o posterior a hoy. Un cliente no puede tener dos titularidades abiertas del mismo lote. |
| `propietarios_lot_history` | Historial por lote: `alta`, `traspaso`, `baja`, `edicion`, `importacion`. |
| `propietarios_attachments` | Adjuntos (patrón de Tareas): subida pendiente sin lote, `backend` + `ref` del almacenamiento de archivos, limpieza por trabajo. |

Todo se filtra por empresa (cada empresa tiene su base de datos). Todo el que tiene `propietarios.view` ve todos los desarrollos.
Solo se muestran clientes visibles (`origin_company_code = '' OR shared`, sin archivar).

## Rutas (UI nativa, `/modules/propietarios/ui`, inicio `desarrollos`)

| Pantalla | Qué muestra |
| --- | --- |
| `desarrollos` | Lista con métricas (lotes, área total, titulares vigentes). Con `propietarios.admin`, formulario para crear un desarrollo. |
| `desarrollo?id` | Lotes del desarrollo con filtro por estado y búsqueda, totales de área por estado, enlace al mapa; edición y archivo (admin). |
| `lote?id` | Datos del lote, titulares vigentes (y anteriores), cotitulares, adjuntos, historial y botón **Ver en mapa**. `lote?development=<id>` abre el formulario de un lote nuevo. |
| `traspaso?lot` | Cambio de titularidad: fecha, hasta 4 titulares nuevos (campo con sugerencias de clientes) con porcentaje, y notas. Vacío = baja. |
| `titularidad?id` | Editar porcentaje y fechas de una titularidad (historial `edicion`). |
| `propietarios` | Clientes con titularidades vigentes: lotes y área total; búsqueda por nombre o correo. |
| `propietario?id` | Lotes vigentes y pasados de un cliente; botón para abrir su ficha en Clientes. |
| `buscar?q` | Busca por número de lote o de registro en todos los desarrollos. |
| `importar` | Pantalla de las extensiones de importación (solo con `propietarios.import` y alguna fuente activa). |

Rutas de apoyo: `POST /files` y `GET /files/{id}` (adjuntos, sin límite de tamaño, descarga siempre como archivo con `safeContentType`) y
`GET /suggest/customers` (exige `propietarios.manage` y `clientes.view`; solo clientes visibles, máximo 6, texto recortado a 200).

## Permisos

- `propietarios.view`: ver desarrollos, lotes, titulares, historial y adjuntos.
- `propietarios.manage`: crear y editar lotes, registrar cambios de titularidad y cotitulares, adjuntar archivos.
- `propietarios.admin`: crear, editar y archivar desarrollos; archivar lotes.
- `propietarios.import`: importar con extensiones (permiso de extensión: `propietarios.import.write`).

## Cambio de titularidad

En una transacción, con el lote bloqueado (`FOR UPDATE`): cierra las titularidades abiertas (`ends_on` = fecha del cambio), abre las nuevas
(los clientes deben ser visibles, sin repetidos, porcentajes sumando 100 % como máximo), pasa el lote a `vendido` si estaba `disponible` o
`reservado` y escribe el historial (`traspaso`, o `baja` si no hay titulares nuevos). Una fecha anterior al inicio de una titularidad
abierta se rechaza. No escribe en `customer_history`: el historial del cliente se lee de las tablas del módulo (ver "Historial del cliente").

## MCP (agentes)

`list_developments`, `search_lots`, `get_lot`, `search_owners`, `get_owner` (todas `propietarios.view`, solo lectura),
`register_ownership_change` y `add_lot` (`propietarios.manage`). Cada herramienta respeta los permisos en vivo del usuario y usa las mismas
reglas que las pantallas. Ninguna recibe credenciales. Los adjuntos solo se gestionan desde la app. Las extensiones de importación suman sus
herramientas con `PropietariosImportSource.mcpTools`.

## Importación

Las extensiones (por ejemplo `propietarios_monday`) implementan `PropietariosImportSource` y entregan `ImportedLot` a
`PropietariosImportApply`: `summary` (vista previa pura), `ensureDevelopment`, `apply` (una transacción por fila, candado por `import_key`,
idempotente) y `attachFile`. Reglas de `apply`: lote por `import_key`; un lote del mismo número sin clave se adopta; propietarios por correo
(cliente visible) o por nombre exacto entre clientes de tipo `propietarios`, y si no existen se crean; si los porcentajes suman más de 100 la
fila se aplica sin porcentajes y se anota en el historial. Tras confirmar avisa a Clientes de los clientes nuevos; no escribe nada en el historial del cliente. El trabajo `import-runner` corre cada minuto con un presupuesto de 40 segundos.

Nota: quien tiene `propietarios.import` crea clientes nuevos en Clientes al aplicar una importación (igual que Membresía), sin necesitar
permisos de Clientes. Un traspaso no cobra cuotas ni cargos: eso queda fuera de 0.2.0.

## Historial del cliente

Desde 0.2.0 el módulo ya no escribe en `customer_history`. Clientes pregunta a `PropietariosCustomerTimeline.timeline` (permiso
`propietarios.view`, solo si el módulo está activo en la empresa), que lee `propietarios_ownerships` de ese cliente, de la más nueva a la
más vieja y como mucho `query.limit` entradas, cada una con enlace a la pantalla `lote`. Igual que las pantallas, no muestra lotes ni
desarrollos archivados:

- `propietario_alta` "Propietario del lote N": fecha `starts_on` (o la de creación si no hay); detalle "{desarrollo} · desde {fecha}" y
  "Participación: X%" si hay.
- `propietario_baja` "Dejó de ser propietario del lote N": solo si `ends_on` ya llegó (hoy o antes), con esa fecha.
- Traspaso: si en el mismo lote otra persona empezó el mismo día en que esta terminó, la salida es `propietario_traspaso_salida`
  "Traspasó el lote N" y la entrada del otro cliente `propietario_traspaso_entrada` "Recibió el lote N por traspaso", en lugar de baja y
  alta. El otro titular no se nombra ni se lee (solo se comprueba que exista); tampoco hay notas ni adjuntos.

Las importaciones de Monday no escriben nada: lo importado sale con su fecha real. La función pura `PropietariosCustomerTimeline.entries`
(filas a entradas) tiene pruebas.

## Mapa

No hay una pieza nativa de mapa en la interfaz del Core: **Ver en mapa** abre un enlace externo (el `map_url` del lote si empieza por
`https://`; si no, `https://www.google.com/maps?q=<lat>,<lng>`). Pieza faltante: un mapa interactivo con los lotes (pendiente en el Core).

## Fuera de 0.2.0: cuotas y cargos

Las tablas previstas para una versión posterior, sin cambios en V001: `propietarios_fee_plans`, `propietarios_charges (lot_id, customer_id, …)`
y `propietarios_payments`.

## Diferencia con la extensión `inmobiliaria` del CRM

`inmobiliaria` es el inventario comercial de propiedades en venta; Propietarios es el registro de titulares de los lotes de un desarrollo
(quién es dueño hoy y quién lo fue). Integración posible más adelante: al cerrar una venta en `inmobiliaria`, proponer el traspaso del lote.

## Cambios en 0.2.1 (rendimiento)

- Migración `V002__rendimiento.sql`: extensión `pg_trgm` e índices GIN de trigramas sobre `lower(lot_number)`, `lower(register_number)` y `lower(property_name)` (lotes sin archivar) para la búsqueda de texto de lotes.
- Subidas: el contenido se guarda sin conexión abierta; la transacción corta (candado por usuario, conteo e INSERT) se abre después. Si falla, se borra lo guardado.
- Limpieza de adjuntos: reclama cada fila (`delete_pending` con `SKIP LOCKED`) antes de borrar, para no pisar un `attach` concurrente.
- Importación: titularidades existentes en una sola consulta, inserción por lote (`executeBatch`) y el lote solo se actualiza si cambió algo.
- `listDevelopments`: LIMIT a los desarrollos primero y métricas por `LATERAL`.

## Trabajos

Las notas nuevas las traduce el único trabajo `text-intake` del Core (cada minuto) con las `textSpecs` del módulo; los dueños de un lote (nombres, contactos y códigos) se enmascaran en las notas del lote, del desarrollo y de la titularidad; con más de 500 dueños esas notas no se envían al traductor (se muestran tal cual). `attachments-cleanup` (cada hora): borra adjuntos quitados y subidas cuyo formulario no se guardó en 24 horas. `import-runner` (cada minuto).

## Registro de actividad (0.4.0, needs Core 0.12.0)

Cada alta, cambio, archivo, traspaso, titular, adjunto y la importacion de lotes queda en el registro de actividad de la empresa con quien lo hizo (tambien por agente MCP). El historial del lote y del cliente sigue igual. El modulo no tiene ajustes propios. Un traspaso o un cotitular que cambia el estado del lote lo deja en la misma fila. La importacion deja una fila por desarrollo, lote (con sus datos clave o, al repetir, lo que cambio), cliente creado, grupo de titulares y adjunto, todo en la transaccion de la fila del tablero.

## Languages (0.3.0, needs Core 0.10.0)

Every text the module shows (screens, errors, confirmations, permissions and the module definition) is available in
Spanish (source) and English: the code writes `tr("Texto en espanol")` and the English catalog is
`server/src/main/resources/modules/propietarios/i18n/en.json`. The lot statuses are stored and parsed in Spanish
and translated only where they are shown. Developments, lots, owners, customers, file names and the MCP tools
(names, descriptions and results) are not translated; neither are the history texts already written to the database
("Alta de:", "Baja de:", the lot diffs and the import notes). Values the app sends back (`op`, ids, filters, the
"Todos" option value) never change with the language.

## Espacio de almacenamiento de la empresa (0.5.0, necesita Core 0.13.0)

- `POST /files` consulta el espacio de la empresa (`ModuleFiles.checkRoom`, STORAGE_QUOTA.md) antes de leer el cuerpo y responde
  `413 STORAGE_QUOTA_EXCEEDED`, `507 STORAGE_DISK_FULL` o `429 STORAGE_BUSY` con `{code, message}`. Si el limite se alcanza
  mientras llega el archivo, la subida se corta, no queda archivo y la respuesta es la misma. El maximo por archivo no cambia.

## 0.6.1: textos de las herramientas MCP más cortos

Las descripciones, los esquemas y la guía (`instructions`) de las herramientas MCP se recortaron para que el asistente envíe menos texto fijo: las reglas comunes (avisos, confirmaciones, permisos) se dicen una vez en la guía del módulo y las propiedades ya no repiten su nombre ni «opcional». Sin cambios de comportamiento, de nombres, de propiedades ni de migraciones.

## 0.7.0: traducción de textos (needs Core 0.26.0)

Migración V003 (`text_record_install` del Core). Las notas de desarrollos, lotes y titularidades se traducen al español con el mecanismo común del Core; el original queda en `text_original` y quien lee en otro idioma lo ve tal cual. Nunca van al traductor los nombres, ubicaciones, número de lote o de registro, la propiedad ni los datos del titular. El historial de titularidad (`propietarios_lot_history`) es texto del sistema y no se traduce. Las listas solo leen la caché; abrir la pantalla encola; importar no encola; «Ver como» no escribe. El registro de actividad guarda solo «N caracteres» de las notas.
