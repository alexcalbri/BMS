BEGIN;

-- Tamano real (en bytes) de la imagen del producto: al reemplazarla o quitarla se devuelve a la cuota de almacenamiento de la empresa.
-- Nulo = sin imagen (o una imagen guardada antes de esta migracion, que se descuenta como 0).
ALTER TABLE pos_products ADD COLUMN image_size BIGINT CHECK (image_size IS NULL OR image_size >= 0);

-- La busqueda del catalogo usa LIKE sobre nombre, nombre corto y SKU y no aprovechaba este indice trigram.
DROP INDEX IF EXISTS pos_products_name_trgm_idx;

COMMIT;
