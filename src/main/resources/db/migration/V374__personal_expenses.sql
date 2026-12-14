-- Personal expenses: money a member, branch leader or secretary spends out of
-- their own pocket (fuel, food, accommodation ...) instead of donating money,
-- recorded per login account, optionally against an activity, with any number
-- of attached files (receipts, photos).

CREATE TABLE expense_categories (
    id         SMALLINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    code       VARCHAR(50)  NOT NULL UNIQUE,
    label_km   VARCHAR(100) NOT NULL,
    label_en   VARCHAR(100),
    is_active  BOOLEAN      NOT NULL DEFAULT TRUE,
    created_at TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ  NOT NULL DEFAULT NOW(),

    CONSTRAINT chk_expense_category_code_not_blank
        CHECK (BTRIM(code) <> ''),
    CONSTRAINT chk_expense_category_label_km_not_blank
        CHECK (BTRIM(label_km) <> '')
);

INSERT INTO expense_categories (code, label_km, label_en) VALUES
    ('TRAVEL',        'ការធ្វើដំណើរ', 'Travel'),
    ('FOOD',          'អាហារ',        'Food'),
    ('ACCOMMODATION', 'ការស្នាក់នៅ',  'Accommodation'),
    ('OTHER',         'ផ្សេងៗ',       'Other');

CREATE TABLE personal_expenses (
    id          BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id     BIGINT        NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    name        VARCHAR(255)  NOT NULL,
    category_id SMALLINT      REFERENCES expense_categories (id),
    amount_khr  NUMERIC(14,2) NOT NULL DEFAULT 0,
    amount_usd  NUMERIC(14,2) NOT NULL DEFAULT 0,
    activity_id BIGINT        REFERENCES activities (id) ON DELETE SET NULL,
    spent_on    DATE          NOT NULL,
    created_at  TIMESTAMPTZ   NOT NULL DEFAULT NOW(),
    updated_at  TIMESTAMPTZ   NOT NULL DEFAULT NOW(),

    CONSTRAINT chk_personal_expense_name_not_blank
        CHECK (BTRIM(name) <> ''),
    CONSTRAINT chk_personal_expense_amounts
        CHECK (amount_khr >= 0 AND amount_usd >= 0
               AND (amount_khr > 0 OR amount_usd > 0))
);

CREATE INDEX idx_personal_expenses_user_date
    ON personal_expenses (user_id, spent_on DESC);

CREATE INDEX idx_personal_expenses_activity
    ON personal_expenses (activity_id);

CREATE TABLE personal_expense_files (
    expense_id BIGINT NOT NULL REFERENCES personal_expenses (id) ON DELETE CASCADE,
    file_id    BIGINT NOT NULL REFERENCES files (id),
    sort_order INT    NOT NULL DEFAULT 0,

    PRIMARY KEY (expense_id, file_id)
);

CREATE INDEX idx_personal_expense_files_file
    ON personal_expense_files (file_id);
