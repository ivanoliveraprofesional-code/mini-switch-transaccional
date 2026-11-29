import Switch.Ledger
import Switch.Authorizer
import Switch.HashChain
import Switch.Qr
import Switch.Terminal

/-! Auditoria de axiomas: ningun teorema puede depender de `sorryAx`. El pipeline falla si aparece. -/
#print axioms Switch.ledger_always_balanced
#print axioms Switch.authorize_idempotent
#print axioms Switch.available_eq_ledger_minus_holds
#print axioms Switch.available_never_negative
#print axioms Switch.anchored_chains_equal
#print axioms Switch.tamper_detected
#print axioms Switch.sharded_anchored_equal
#print axioms Switch.sharded_tamper_detected
#print axioms Switch.merkle_root_injective
#print axioms Switch.invalid_mac_no_effect
#print axioms Switch.reverse_idempotent
#print axioms Switch.reverse_invalid_mac_no_effect
#print axioms Switch.reversal_before_original
#print axioms Switch.reversal_restores_balances
#print axioms Switch.advise_idempotent
#print axioms Switch.pin_blocked_no_money
#print axioms Switch.advice_then_late_original_no_double_debit
#print axioms Switch.credit_idempotent
#print axioms Switch.credit_collision_no_effect
#print axioms Switch.Qr.token_consumed_at_most_once
#print axioms Switch.Qr.exactly_one_final
#print axioms Switch.Qr.every_session_closes
#print axioms Switch.Qr.partial_only_from_authorized
#print axioms Switch.capture_idempotent
#print axioms Switch.capture_never_changes_clients
#print axioms Switch.reverse_without_hold_no_money
#print axioms Switch.Terminal.revoked_is_final
#print axioms Switch.Terminal.revoked_no_money_forever
#print axioms Switch.Terminal.quarantined_no_money_until_release
#print axioms Switch.Terminal.only_release_reactivates
