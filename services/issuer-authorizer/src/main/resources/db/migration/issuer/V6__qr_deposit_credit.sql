-- M3: credito de depositos QR verificados (0220). El efectivo entra por las terminales: la contrapartida es la caja de
-- terminales (SYS-ATM-CASH), que el clearing (M5) concilia contra los arqueos.
INSERT INTO account (account_id, kind, currency) VALUES ('SYS-ATM-CASH', 'SYSTEM', '032');

ALTER TABLE ledger_journal DROP CONSTRAINT ledger_journal_kind_check;
ALTER TABLE ledger_journal ADD CONSTRAINT ledger_journal_kind_check
    CHECK (kind IN ('FUNDING', 'HOLD', 'HOLD_RELEASE', 'CAPTURE', 'DEPOSIT'));
