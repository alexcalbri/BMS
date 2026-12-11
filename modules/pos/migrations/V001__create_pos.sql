BEGIN;

-- Punto de venta, paso 1: ajustes, impuestos, estaciones de preparacion y catalogo. Dinero en NUMERIC con moneda de 3 letras.
-- El precio de catalogo se guarda SIN impuesto (price_net, 4 decimales) para que el precio con impuesto, al recalcularse, de lo que se tecleo.
CREATE EXTENSION IF NOT EXISTS pg_trgm;

-- Ajustes del modulo: una sola fila por empresa.
CREATE TABLE pos_settings (
    id SMALLINT PRIMARY KEY DEFAULT 1 CHECK (id = 1),
    currency CHAR(3) NOT NULL DEFAULT 'USD' CHECK (currency ~ '^[A-Z]{3}$'),
    -- Solo cambia como se muestran y se editan los precios; el catalogo siempre guarda el neto.
    prices_include_tax BOOLEAN NOT NULL DEFAULT TRUE,
    -- Zona horaria de la empresa: decide el dia local de las exoneraciones y de la serie diaria de comandas (el codigo la valida con ZoneId).
    time_zone TEXT NOT NULL DEFAULT 'America/Panama' CHECK (length(time_zone) BETWEEN 1 AND 64),
    service_charge_percent NUMERIC(5,2) NOT NULL DEFAULT 0 CHECK (service_charge_percent BETWEEN 0 AND 100),
    service_charge_taxable BOOLEAN NOT NULL DEFAULT FALSE,
    tip_suggestions NUMERIC(5,2)[] NOT NULL DEFAULT '{10}' CHECK (cardinality(tip_suggestions) <= 4),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);

INSERT INTO pos_settings (id) VALUES (1);

-- Tasas de impuesto. "active" es el interruptor manual; una tasa apagada o exonerada deja de cobrarse en las ventas nuevas.
CREATE TABLE pos_tax_rates (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    code TEXT NOT NULL UNIQUE CHECK (code ~ '^[A-Z0-9_]{1,16}$'),
    name TEXT NOT NULL CHECK (length(name) BETWEEN 1 AND 60),
    percent NUMERIC(7,4) NOT NULL CHECK (percent BETWEEN 0 AND 100),
    active BOOLEAN NOT NULL DEFAULT TRUE,
    is_default BOOLEAN NOT NULL DEFAULT FALSE,
    sort_order INT NOT NULL DEFAULT 0,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);

-- Una sola tasa por defecto.
CREATE UNIQUE INDEX pos_tax_rates_default_idx ON pos_tax_rates (is_default) WHERE is_default;

INSERT INTO pos_tax_rates (code, name, percent, active, is_default, sort_order) VALUES ('ITBMS7', 'ITBMS 7 %', 7, TRUE, TRUE, 0);

-- Exoneraciones por fechas (fecha local de la empresa, ambos extremos incluidos). Una cancelada no cuenta.
CREATE TABLE pos_tax_exemptions (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    tax_rate_id UUID NOT NULL REFERENCES pos_tax_rates(id) ON DELETE RESTRICT,
    starts_on DATE NOT NULL,
    ends_on DATE NOT NULL,
    label TEXT NOT NULL CHECK (length(label) BETWEEN 1 AND 80),
    cancelled BOOLEAN NOT NULL DEFAULT FALSE,
    created_by UUID,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CHECK (ends_on >= starts_on)
);

CREATE INDEX pos_tax_exemptions_rate_idx ON pos_tax_exemptions (tax_rate_id, starts_on, ends_on) WHERE NOT cancelled;

-- Estaciones de preparacion (cocina, barra). No tienen impresora en el servidor: la impresora es del dispositivo.
CREATE TABLE pos_prep_stations (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    name TEXT NOT NULL CHECK (length(name) BETWEEN 1 AND 40),
    active BOOLEAN NOT NULL DEFAULT TRUE,
    sort_order INT NOT NULL DEFAULT 0
);

CREATE UNIQUE INDEX pos_prep_stations_name_idx ON pos_prep_stations (lower(name));

INSERT INTO pos_prep_stations (name, sort_order) VALUES ('Cocina', 0), ('Barra', 1);

CREATE TABLE pos_categories (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    name TEXT NOT NULL CHECK (length(name) BETWEEN 1 AND 60),
    -- Uno de UiLabelColor.all; el codigo lo valida.
    label_color TEXT,
    prep_station_id UUID REFERENCES pos_prep_stations(id) ON DELETE SET NULL,
    sort_order INT NOT NULL DEFAULT 0,
    active BOOLEAN NOT NULL DEFAULT TRUE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX pos_categories_order_idx ON pos_categories (active, sort_order);

-- Nada se borra: un producto se archiva (active = FALSE).
CREATE TABLE pos_products (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    category_id UUID NOT NULL REFERENCES pos_categories(id) ON DELETE RESTRICT,
    name TEXT NOT NULL CHECK (length(name) BETWEEN 1 AND 120),
    -- Lo que sale en el boton y en la comanda.
    short_name TEXT CHECK (short_name IS NULL OR length(short_name) BETWEEN 1 AND 40),
    description TEXT NOT NULL DEFAULT '' CHECK (length(description) <= 500),
    sku TEXT CHECK (sku IS NULL OR length(sku) BETWEEN 1 AND 40),
    -- Neto (sin impuesto) con 4 decimales.
    price_net NUMERIC(14,4) NOT NULL DEFAULT 0 CHECK (price_net >= 0),
    open_price BOOLEAN NOT NULL DEFAULT FALSE,
    -- Manda sobre la estacion de la categoria.
    prep_station_id UUID REFERENCES pos_prep_stations(id) ON DELETE SET NULL,
    -- Agotado o no.
    available BOOLEAN NOT NULL DEFAULT TRUE,
    -- Archivado o no.
    active BOOLEAN NOT NULL DEFAULT TRUE,
    sort_order INT NOT NULL DEFAULT 0,
    image_backend TEXT,
    image_ref TEXT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CHECK ((image_backend IS NULL) = (image_ref IS NULL))
);

CREATE UNIQUE INDEX pos_products_sku_idx ON pos_products (lower(sku)) WHERE sku IS NOT NULL;
CREATE INDEX pos_products_category_idx ON pos_products (category_id, sort_order) WHERE active;
CREATE INDEX pos_products_name_trgm_idx ON pos_products USING gin (lower(name) gin_trgm_ops);

-- Si un producto tiene alguna variante activa, la venta pide elegir la variante (su precio reemplaza al del producto).
CREATE TABLE pos_product_variants (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    product_id UUID NOT NULL REFERENCES pos_products(id) ON DELETE RESTRICT,
    name TEXT NOT NULL CHECK (length(name) BETWEEN 1 AND 40),
    price_net NUMERIC(14,4) NOT NULL CHECK (price_net >= 0),
    sort_order INT NOT NULL DEFAULT 0,
    active BOOLEAN NOT NULL DEFAULT TRUE
);

CREATE INDEX pos_product_variants_product_idx ON pos_product_variants (product_id, sort_order);

-- Tasas NORMALES de un producto. Apagar una tasa no la quita de aqui.
CREATE TABLE pos_product_taxes (
    product_id UUID NOT NULL REFERENCES pos_products(id) ON DELETE RESTRICT,
    tax_rate_id UUID NOT NULL REFERENCES pos_tax_rates(id) ON DELETE RESTRICT,
    PRIMARY KEY (product_id, tax_rate_id)
);

CREATE TABLE pos_modifier_groups (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    name TEXT NOT NULL CHECK (length(name) BETWEEN 1 AND 60),
    min_select SMALLINT NOT NULL DEFAULT 0 CHECK (min_select >= 0),
    -- NULL = sin tope.
    max_select SMALLINT CHECK (max_select IS NULL OR max_select >= GREATEST(min_select, 1)),
    sort_order INT NOT NULL DEFAULT 0,
    active BOOLEAN NOT NULL DEFAULT TRUE
);

CREATE TABLE pos_modifiers (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    group_id UUID NOT NULL REFERENCES pos_modifier_groups(id) ON DELETE RESTRICT,
    name TEXT NOT NULL CHECK (length(name) BETWEEN 1 AND 60),
    -- Los modificadores usan las tasas del producto.
    price_delta_net NUMERIC(14,4) NOT NULL DEFAULT 0 CHECK (price_delta_net >= -99999),
    available BOOLEAN NOT NULL DEFAULT TRUE,
    sort_order INT NOT NULL DEFAULT 0,
    active BOOLEAN NOT NULL DEFAULT TRUE
);

CREATE INDEX pos_modifiers_group_idx ON pos_modifiers (group_id, sort_order);

CREATE TABLE pos_product_modifier_groups (
    product_id UUID NOT NULL REFERENCES pos_products(id) ON DELETE RESTRICT,
    group_id UUID NOT NULL REFERENCES pos_modifier_groups(id) ON DELETE RESTRICT,
    sort_order INT NOT NULL DEFAULT 0,
    PRIMARY KEY (product_id, group_id)
);

COMMIT;
