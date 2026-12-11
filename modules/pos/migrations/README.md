# Migraciones del Punto de venta

Se aplican en orden a la base de datos de cada empresa. Nunca se edita una migracion ya publicada: un cambio nuevo es un archivo `V0xx__descripcion.sql` con el siguiente numero libre, registrado en `migrationPaths`.

| Archivo | Contenido |
| --- | --- |
| `V001__create_pos.sql` | Ajustes (`pos_settings`), tasas (`pos_tax_rates`, con ITBMS 7 %) y exoneraciones por fechas (`pos_tax_exemptions`), estaciones de preparacion (`pos_prep_stations`, con Cocina y Barra), categorias, productos, variantes, tasas por producto, grupos de modificadores, modificadores y su enlace con los productos. |
| `V002__image_size_and_cleanup.sql` | `pos_products.image_size` (bytes de la imagen, para la cuota) y baja del indice trigram `pos_products_name_trgm_idx`. |

El precio se guarda sin impuesto (`price_net`, `NUMERIC(14,4)`). Las series de numeracion (`receipt`, `order`, `cash_session`) viven en `document_sequences` del Core, no aqui.
