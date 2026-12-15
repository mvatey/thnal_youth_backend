-- Personal expenses no longer have a category: the column on the expense and
-- the lookup table behind it (and its Variable page entry) are removed.
ALTER TABLE personal_expenses DROP COLUMN IF EXISTS category_id;

DROP TABLE IF EXISTS expense_categories;
