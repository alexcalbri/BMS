# Modulo Punto de venta (POS)

Version 0.2.1. Estado: en desarrollo (`.development`). Requiere Core 0.29.0 (dinero e impuestos, numeracion y contrato de impresion). Las pantallas usan la tabla agrupada (app 0.16.0) y la impresion de prueba (app 0.23.0): el `minAppVersion` lo fija el dueno al publicar.

Paso 1 del punto de venta: las piezas comunes. Trae el catalogo, los precios, los impuestos, los ajustes, las series de numeracion, los tickets (recibo y comanda), las pantallas de catalogo y ajustes, las rutas HTTP y las herramientas del asistente. Las ventas llegan en los siguientes pasos.

## Reglas del dueno

- El precio de catalogo se guarda SIN impuesto (`price_net`, 4 decimales). Se muestra y se edita con o sin impuesto segun `pos_settings.prices_include_tax` (por defecto con impuesto). Lo tecleado se convierte a neto con las tasas NORMALES del producto, esten vigentes o no.
- Las tasas se activan y desactivan, y ademas se exoneran por fechas (`pos_tax_exemptions`, desde/hasta, dia local segun `pos_settings.time_zone`). Una tasa no vigente no se cobra en ventas nuevas: el cliente paga el neto mas las tasas vigentes (un plato de 10,70 con ITBMS 7 % pasa a 10,00).
- `UnitPrice` expone tambien las tasas exoneradas (`exemptRates`) y el precio normal, porque el recibo mostrara "Impuesto exonerado" como dato informativo que no se suma al total.
- Estaciones de preparacion (Cocina, Barra) sin impresora en el servidor. Sin inventario, sin factura fiscal, 100 % en linea.
- Nada se borra: productos, categorias, variantes y modificadores se archivan.

## Datos (base de cada empresa)

Migraciones `migrations/V001__create_pos.sql` y `migrations/V002__image_size_and_cleanup.sql` (tamano real de la imagen del producto, `image_size`, para devolverlo a la cuota al reemplazarla o quitarla; y se elimina el indice trigram del nombre, que la busqueda no usaba).

- `pos_settings`: una fila (moneda, precios con impuesto, zona horaria, cargo por servicio, propinas sugeridas).
- `pos_tax_rates` (ITBMS 7 % por defecto, una sola tasa por defecto) y `pos_tax_exemptions`.
- `pos_prep_stations` (Cocina y Barra de ejemplo).
- `pos_categories`, `pos_products`, `pos_product_variants`, `pos_product_taxes`, `pos_modifier_groups`, `pos_modifiers`, `pos_product_modifier_groups`.

Al duplicar una empresa se copian ajustes, tasas, estaciones, categorias, productos, variantes, enlaces, grupos y modificadores; las exoneraciones no, y las imagenes quedan sin asignar.

## Numeracion

Series del Core (`access.documentNumbersFor("pos")`), definidas al arrancar y al usar los ajustes: `receipt` (prefijo `R-`, sin reinicio), `order` (prefijo `C-`, reinicio diario en la zona horaria de la empresa) y `cash_session` (prefijo `T-`).

## Permisos

| Permiso | Para que |
| --- | --- |
| `pos.view` | Entrar al punto de venta y ver el catalogo. |
| `pos.catalog.manage` | Productos, categorias, variantes, modificadores, precios e impuestos de cada producto. |
| `pos.catalog.availability` | Marcar agotado o disponible. |
| `pos.settings.manage` | Moneda, tasas, exoneraciones, cargo por servicio, propinas, estaciones y series. |

El dueno del negocio y el del servidor tienen todos. "Ver como" es solo lectura: ninguna escritura del modulo se ejecuta mientras se observa.

## Pantallas (`/modules/pos/ui/{pantalla}`)

Inicio (conteos e impuestos de hoy), Catalogo (tabla agrupada por categoria con filtros, precio normal y de hoy, y disponibilidad editable en la celda), Producto (secciones General, Impuestos, Modificadores e Imagen, y variantes), Categorias, Modificadores (grupos y sus modificadores) y, con `pos.settings.manage`, Ajustes: Moneda y recibo, Impuestos (apagar, encender y exonerar por fechas), Estaciones, Numeracion e Impresion (botones de prueba por destino). Sin `pos.catalog.manage` los formularios son de solo lectura. Un formulario rechazado vuelve a dibujarse con el aviso y lo tecleado.

## Rutas

- `GET /modules/pos/ui/{pantalla}`: cada pantalla pide su permiso (ajustes: `pos.settings.manage`; editar una categoria: `pos.catalog.manage`; el resto: `pos.view`).
- `POST /modules/pos/catalog/{operacion}`: `pos.catalog.manage`; las de disponibilidad (`product-availability`, `modifier-availability`) piden `pos.view` y ademas `pos.catalog.availability` o `pos.catalog.manage`.
- `POST /modules/pos/settings/{operacion}`: `pos.settings.manage`.
- `POST /modules/pos/images/upload?product=` (`pos.catalog.manage`; JPEG, PNG o WebP de hasta 1 MB reconocidos por su contenido) y `GET /modules/pos/images/{producto}` (`pos.view`).
- `POST /modules/pos/print/test?target=` y `POST /modules/pos/print/report` (`pos.view`).

Los nombres, nombres cortos, SKU y estaciones no admiten saltos de linea ni caracteres de control. Los topes por empresa (productos activos, tasas, exoneraciones vigentes, estaciones, categorias, grupos, variantes) se comprueban con un bloqueo de la empresa dentro de la transaccion, y los productos activos y archivados juntos no pasan de 4 veces el tope de activos. Subir una imagen se rechaza en "Ver como" y sin permiso antes de guardar el archivo.

Todas las rutas filtran por la empresa de la sesion y rechazan las escrituras mientras se usa "Ver como".

## Impresion

Destinos: `receipt` (Recibos) y `station:<id>` (una comanda por estacion activa). El recibo muestra el precio con impuesto por linea, el subtotal sin impuestos, cada impuesto, el "Impuesto exonerado" solo como dato (nunca suma al total), el cargo por servicio, el total y las propinas sugeridas; la comanda no lleva precios.

## Herramientas del asistente

`pos_list_categories`, `pos_list_products`, `pos_get_product`, `pos_list_modifier_groups`, `pos_list_tax_rates` (`pos.view`), `pos_set_product_availability` (se ofrece con `pos.view`; el servicio exige `pos.catalog.availability` o `pos.catalog.manage`), `pos_create_product`, `pos_update_product` y `pos_archive_product` (`pos.catalog.manage`). `pos_list_products` y `pos_list_modifier_groups` paginan en SQL (`limit` hasta 50, `offset`, `total` real; los grupos aceptan `group_id`). Usan los permisos vivos del usuario y los mismos servicios que las pantallas; no manejan credenciales ni imagenes.

