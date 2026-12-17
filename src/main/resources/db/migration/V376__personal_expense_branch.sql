-- Each personal expense now belongs to a branch, chosen by the person when they
-- record it (a secretary or branch leader can serve more than one branch).
-- Until now an expense was placed under its owner's single home branch.

ALTER TABLE personal_expenses
    ADD COLUMN branch_id BIGINT REFERENCES branches (id);

-- Existing expenses keep the branch they were being reported under.
UPDATE personal_expenses pe
SET branch_id = COALESCE(u.branch_id, m.branch_id)
FROM users u
LEFT JOIN members m ON m.id = u.member_id
WHERE u.id = pe.user_id;

CREATE INDEX idx_personal_expenses_branch_date
    ON personal_expenses (branch_id, spent_on DESC);
