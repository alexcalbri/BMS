# Extensión `inmobiliaria` (CRM) — 1.2.0

Convierte el CRM en una herramienta de corretaje inmobiliario: inventario maestro de propiedades, captaciones,
transacciones (deals) con sus partes y comisiones, vistas por agente y herramientas MCP. Pensada para reemplazar los
tableros de monday.com "All Real Estate Listings", "Deals", "New listing", "Sellers | New upcoming listings" y los
tableros por agente. Diseño y decisiones de producto: [DISENO.md](DISENO.md).

- Módulo: `crm`, versión mínima **0.28.0** (usa el punto de enganche `CrmScreenProvider`).
- Permisos del paquete: `crm.items.write`, `crm.leads.update`. Sin red ni secretos.
- Migración: `migrations/V001__inmobiliaria.sql` (tablas `ext_inmobiliaria__*`, sin FK a tablas ajenas).
- No depende de `wordpress` ni de `encuentra24`. Si WordPress está activo se puede traer un listado del sitio y, al
  cerrar la venta, marcarlo vendido allí.

## Qué añade

| Pantalla (menú del CRM) | Permiso | Qué hace |
| --- | --- | --- |
| Propiedades (`inmobiliaria_inventory`) | `crm.view` | Inventario filtrable (texto, zona, tipo, estado, agente, precio, "Mis listados"), con "Rebajada" y precio por m². |
| Captaciones (`inmobiliaria_intake`) | `crm.view` | Propiedades pendientes de publicar ("Mis próximos listados") y botón Publicar. |
| Cierres (`inmobiliaria_deals`) | `crm.view` | Transacciones visibles, filtros, "Mis cierres" y cierres estimados por mes (cantidad, precio, comisión). |
| Ficha de propiedad (`inmobiliaria_property`) | `crm.view` | Datos, enlaces por portal (solo http/https), historial de precios, sus transacciones, vincular a un lead. |
| Ficha de transacción (`inmobiliaria_deal`) | `crm.view` | Partes con % y monto, etapa, cierre estimado y real, comentarios. |
| Etapas (`inmobiliaria_stages`) | `crm.settings` | Etapas de la transacción (plantilla ERE) y ajustes (moneda, % de comisión por defecto). |

En la ficha del lead aparece un bloque con sus transacciones como comprador y las propiedades vinculadas.

### Reglas

- **Comisión:** % sobre el precio acordado (o monto total a mano). Cada parte tiene su % **de la comisión total**; la
  ficha avisa si no suman 100 %. Los montos por parte se redondean a 2 decimales.
- **Estados de la propiedad:** Captación → En venta → En negociación → Vendida / Retirada. "Rebajada" se muestra sola
  cuando el precio baja. Una propiedad tiene a lo sumo una transacción ganada; mover transacciones actualiza el estado
  de la propiedad según `InmobiliariaRules.propertyStatusAfter`.
- **Visibilidad:** con `crm.view` se ve todo el inventario; precio y estado los editan el agente del listado, quien la
  creó y quien tiene `crm.leads.all`. Cada agente ve sus transacciones (creadas por él, donde es parte, o de sus
  listados); `crm.leads.all` ve todas. Leads y clientes enlazados solo se muestran o aceptan si el usuario los ve.

## Herramientas MCP

Se publican como `crm_<nombre>` y heredan los permisos vivos del usuario:
`inmobiliaria_search_properties`, `inmobiliaria_get_property`, `inmobiliaria_update_property` (precio y estado),
`inmobiliaria_list_deals`, `inmobiliaria_create_deal`, `inmobiliaria_advance_deal`, `inmobiliaria_closings_by_month`.

## Importar desde otras fuentes

La extensión implementa `CrmImportTarget` (CRM 0.28.0): otra extensión de un solo uso (p. ej. `inmobiliaria_monday`) le
entrega lotes de registros con una clave estable (`import_key`, hasta 120 caracteres, p. ej. `monday:<itemId>`) y
reimportar **actualiza, nunca duplica**. Dos tipos:

- `property`: `title`*, `code`, `kind`, `zone`, `development`, `status`, `agent` (nombre o correo de un usuario del CRM),
  `owner_name`/`owner_email`/`owner_phone`, `lot_area`, `built_area`, `bedrooms`, `bathrooms`, `price`, `previous_price`,
  `currency`, `description`, `notes`, enlaces `link_website`, `link_website_es`, `link_craigslist`, `link_encuentra24`,
  `link_drive`, `link_other` (solo http/https) e `intake`.
- `deal`: `property`* (clave de importación, código o título exacto), `buyer_name`/`buyer_email`, `stage`, `agreed_price`,
  `commission_pct`, `commission_amount`, `estimated_close_on`, `closed_on`, `comments` y partes por nombre separadas por coma
  (`seller`, `seller_agent`, `seller_lawyer`, `seller_referral`, `buyer`, `buyer_agent`, `buyer_lawyer`, `agents`, `brokers`).

Reglas: estados FOR SALE/REDUCED → En venta, SOLD → Vendida, vacío → En venta (Captación con `intake`); fechas
`AAAA-MM-DD` y `MM/DD/AAAA`. `intake` solo vale **al crear**: al actualizar nunca se baja una propiedad a Captación. Un
estado o un tipo desconocido no omite la fila: se usa el de por defecto (al actualizar se deja el que tenía) y queda un aviso.
Un agente o vendedor que no se encuentra queda escrito en las notas; el comprador se enlaza al lead abierto con ese correo (si
es visible) o queda como parte. Al reimportar, lo que la fuente trae vacío no borra lo que ya hay, el precio cambia con
`changePrice` (con historial) y los efectos de etapa solo se aplican si la etapa cambia.

- **Deduplicación entre tableros:** si no hay propiedad con esa `import_key`, se busca por `code` (sin distinguir
  mayúsculas) y, si el registro no trae código, por título normalizado + zona cuando hay UNA sola coincidencia. Si se encuentra
  se actualiza esa propiedad y, si no tenía `import_key`, se le asigna la de este registro; si ya tenía otra, se deja y el
  aviso dice "Fusionada con <código o título>".
- **Etapas:** el nombre se recorta a 60 caracteres. Una etapa abierta desconocida usa la primera abierta (con aviso); una
  ganada o perdida usa la primera con ese resultado y solo se crea si no existe ninguna.
- **Transacciones sobre propiedades Vendidas/Retiradas:** no se reabren; la transacción se crea sin efectos sobre la propiedad
  (con aviso). Una Ganada sobre una propiedad que ya tiene una ganada se omite con error. Sin `closed_on` se usa la fecha de
  venta de la propiedad y, si no hay, hoy (con aviso).
- **Sin efectos externos:** la importación no llama a WordPress ni marca nada vendido allí.
- **Topes:** hasta 500 registros por lote (si no, se rechaza entero con `failedKeys` de todos) y 5000 caracteres por valor;
  los enlaces por encima de 20 se recortan con aviso.
- **Resultado:** `problems` solo lleva errores (registros no guardados, cuya clave va a `failedKeys`); los avisos de registros
  guardados van a `warnings` ("<importKey>: aviso").
- **Permisos y confianza:** el importador ve todo (actúa como gerente con `crm.settings`). `CrmImportTarget` está dentro del
  modelo de confianza de extensiones: cualquier extensión del CRM podría llamarlo, así que la llamante debe comprobar
  `crm.settings` antes. La clave `import_key` queda en los datos aunque la extensión de origen se desinstale.

## Historial del cliente

La extensión escribe hitos en el historial del cliente de la empresa (Clientes, pestaña de cada empresa) con
`ModuleAccessService.recordCustomerEvent`, atribuidos al módulo `crm`. Nunca rompe la operación: si Clientes no está no escribe nada; si
la escritura falla, `recordCustomerEvent` la deshace en su savepoint y registra un aviso y el cierre o la captación siguen.

- **Venta cerrada** (`inmueble_compra` / `inmueble_venta`): al entrar una transacción en una etapa ganada, una entrada
  "Compra de propiedad {código}" por cada comprador (el de la transacción y las partes Comprador con cliente) y
  "Venta de propiedad {código}" por cada vendedor (partes Vendedor con cliente y el propietario de la propiedad). El detalle
  es solo "Cerrada el {fecha}"; la entrada lleva la fecha de cierre (inicio del día, UTC) y enlaza a la
  transacción. `sourceRef` = `deal:{id}:won:{buyer|seller}:{cliente}`: cerrar otra vez no duplica.
- **Captación** (`inmueble_captacion`): al crear a mano una propiedad con propietario, o asignarle o cambiarle el propietario a
  mano, "Propiedad en captación {código}" (sin detalle, con enlace a la propiedad) para el propietario (`property:{id}:owner:{cliente}`).
- No se escribe nada por cada vínculo propiedad-lead: eso ya queda como ítem del lead en el CRM.

**Privacidad.** La extensión solo escribe: las filas van a `customer_history` de Clientes con `module_id = crm`. Quien las lee es
la pestaña de historial de Clientes, que exige `clientes.view` y además filtra por módulo
(`ModuleAccessService.visibleCustomerEventModules`): las filas del módulo `crm` solo se muestran si el CRM está activo en la
empresa y el usuario es dueño del negocio o del servidor, o tiene `crm.view`. Un usuario con `clientes.view` pero sin
`crm.view` no ve estas entradas. Aun así solo llevan el código de la propiedad y la fecha de cierre: nunca su título, zona,
precio acordado, comisiones, porcentajes, notas ni los nombres de las otras partes. El detalle está en la transacción o la
propiedad, a las que enlaza la entrada y que exigen el permiso del CRM.

**Importaciones.** Las importaciones (p. ej. `inmobiliaria_monday`) solo generan la entrada de venta cerrada, con la fecha de
cierre real; crear propiedades importadas (con `import_key`) no escribe captaciones, para no inundar el historial.

**Venta reabierta.** Si una transacción ganada se reabre o se cancela, las entradas ya escritas se quedan (el historial
cuenta lo que pasó); al volver a cerrarla no se duplican.

## Rendimiento (1.1.1)

- **Importación por tramos:** un lote se aplica en transacciones de 50 registros (antes, una sola para todo el lote). Cada
  registro sigue aislado por su savepoint: uno que falla se omite y los demás se guardan, como antes. Lo nuevo: cada tramo
  se confirma al terminar, así que si un error inesperado (p. ej. de conexión) corta el lote, los tramos ya terminados
  quedan guardados; al reimportar, la `import_key` actualiza en vez de duplicar. El resumen (creados, actualizados, omitidos,
  problemas) cuenta cada registro una sola vez.
- **Códigos `P-0001` en lote:** por tramo se toma el bloqueo de códigos y el `max()` una sola vez (solo si algún registro del
  tramo no trae código); el bloqueo se suelta al confirmar el tramo, no al final del lote. Formato sin cambios; un registro
  que falla puede dejar un hueco en la numeración, nunca un código repetido.
- **Listados:** no aplicaba añadir índices: el orden por defecto de propiedades y las zonas ya los cubren `properties_updated_idx` y
  `properties_zone_idx` (V001). La búsqueda por texto sigue usando `ILIKE '%x%'` (sin `pg_trgm`, que una extensión no puede
  crear). El listado de transacciones ordena por una columna de la etapa (JOIN), así que ningún índice de una sola tabla lo
  cubre; no se tocó.
- Entrar a una etapa lee las transacciones abiertas y ganadas de la propiedad en una sola consulta.

## Desinstalar

Los ajustes y las etapas sin transacciones se borran siempre. Opciones: `properties` (inventario, enlaces, historial y
los items de leads con `source=inmobiliaria`) y `deals` (transacciones y sus partes), ambas `keep` por defecto. Los
leads y los clientes nunca se borran.

## Código y pruebas

`server/src/main/kotlin/com/ideasdeveloper/bms/extensions/inmobiliaria/`: `InmobiliariaServerExtension` (+ proveedor),
`InmobiliariaModel` (tipos y cálculos puros), `InmobiliariaAccess` (permisos), `InmobiliariaPropiedadesStore` e `InmobiliariaTransaccionesStore` (SQL parametrizado; `InmobiliariaSql` guarda las ayudas comunes),
`InmobiliariaService` (operaciones), `InmobiliariaImport` (destino de importación), `InmobiliariaMcpTools`, `InmobiliariaScreens`/`*PropertyScreens`/`*DealScreens`/`Ui`.

El build central no compila `extensions/**`. Para compilar y probar este paquete junto con el servidor sin tocar el
build, se usa un init script de Gradle que añade sus fuentes al sourceSet de pruebas de `:server`:

```groovy
// verify-ext.init.gradle
allprojects {
    if (path == ':server') {
        afterEvaluate {
            def id = findProperty('verifyExtension')
            if (id == null) return
            def dir = new File(rootDir, "extensions/${id}/server/src")
            kotlin.sourceSets.test.kotlin.srcDir(new File(dir, 'main/kotlin'))
            kotlin.sourceSets.test.kotlin.srcDir(new File(dir, 'test/kotlin'))
            sourceSets.test.resources.srcDir(new File(dir, 'main/resources'))
        }
    }
}
```

```sh
./gradlew -I verify-ext.init.gradle -PverifyExtension=inmobiliaria :server:test --tests '*inmobiliaria*'
```

Las pruebas son puras (sin base de datos): cálculos, permisos, máquina de estados de la venta, formularios, y que la
migración pasa `MigrationTableValidator`. El SQL del almacén aún no se ha probado contra PostgreSQL real.

## Versiones

- **2.1.1** — sin cambios de comportamiento: el acceso a datos se separa por tema en `InmobiliariaPropiedadesStore` y `InmobiliariaTransaccionesStore`, con las ayudas SQL comunes en `InmobiliariaSql`.
- **2.1.0** — traducción de textos (necesita Core 0.26.0). Migración V002 (`text_record_install` del Core). La descripción y las notas de la propiedad, los comentarios de la transacción, las notas de sus partes y la nota de cada cambio de precio se traducen al español con el mecanismo común del Core (la extensión declara sus `textSpecs` y las evalúa el único trabajo `text-intake` del Core donde está habilitada; la limpieza conserva su caché mientras siga habilitada en `tenant_extensions`); el original queda en `text_original` y quien lee en otro idioma lo ve tal cual. Nunca van al traductor el código, el título, la zona, el desarrollo, los enlaces ni el nombre de las partes. Las listas solo leen la caché; abrir la ficha encola; importar no encola; «Ver como» no escribe. Guardar una transacción reescribe sus partes en su mismo sitio (misma fila) para no perder la traducción de las que no cambiaron. El registro de actividad guarda solo «N caracteres» de esos textos. En el formulario de una transacción la nota de cada parte muestra el español guardado.
  Cada fila de partes del formulario lleva el id de la parte que edita (parámetro `rows`): borrar o mover una parte no cruza las notas ni sus originales de las demás. Los textos de una parte, de la transacción y de la propiedad enmascaran a todas las personas de la transacción (las demás partes, sus clientes y agentes, el comprador, el propietario y el agente del listado); los de la propiedad y de sus cambios de precio, a las de todas sus transacciones (también el cliente del lead y los contactos de los clientes de las partes y de los compradores); con más de 500 en una lista el texto no se envía al traductor. El código, el título y la zona de la propiedad se ocultan enteros, nunca como nombres. Guardar una propiedad o una transacción comprueba el permiso antes de leer sus textos.
- **1.1.1** — declara las columnas de cliente (`customerReferences`) para que Clientes las reapunte al fusionar o separar empresas; rendimiento: importación por tramos de 50, códigos reservados por tramo y menos consultas.
- **1.1.0** — historial del cliente: venta cerrada (compra y venta) y captación de propiedades con propietario.
- **1.0.0** — primera versión: inventario, captaciones, transacciones con partes y comisiones, etapas configurables
  (plantilla ERE), vistas por agente, cierres por mes, panel en la ficha del lead y 7 herramientas MCP.

## Idiomas

Bilingüe español/inglés desde la 1.2.0 (necesita Core 0.10.0): los textos del código usan `tr("Texto en español")`, el catálogo inglés está en `server/src/main/resources/extensions/inmobiliaria/i18n/en.json`. Las etiquetas de tipos, estados, resultados y roles se guardan y se comparan en español (`label`) y se muestran con `display`; los valores de los selectores, las claves de importación y los datos de clientes no se traducen. Las herramientas MCP siguen en español.
