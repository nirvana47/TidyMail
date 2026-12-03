ALTER TABLE automation_rules ADD COLUMN review_selection jsonb;

CREATE TABLE automation_rule_conflict_operations (
 rule_id uuid PRIMARY KEY REFERENCES automation_rules(id) ON DELETE CASCADE,
 account_id bigint NOT NULL REFERENCES user_accounts(id) ON DELETE CASCADE,
 preview_id uuid NOT NULL UNIQUE,
 plan jsonb NOT NULL,
 phase text NOT NULL CHECK (phase IN ('RUNNING', 'COMPLETE')),
 updated_at timestamptz NOT NULL DEFAULT now()
);
