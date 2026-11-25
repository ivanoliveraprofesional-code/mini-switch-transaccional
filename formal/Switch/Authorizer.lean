import Switch.Ledger

/-
  Modelo del issuer-authorizer: retiro (0200) con idempotencia, limite diario y holds (M1) y reversos 0420 (M2).

  Correspondencia con Java (`dev.miniswitch.issuer.domain.AuthorizationEngine`):
  - `Request.key`          ↔ IdempotencyKey (terminal, stan, fecha_local, mti_base)
  - `Request.fingerprint`  ↔ AuthorizationRequest.fingerprint()
  - `Request.macValid`     ↔ verificacion de MAC en el gateway (un MAC invalido nunca llega al emisor)
  - orden de chequeos      ↔ 13 monto → 14 cuenta → 61 limite → 51 fondos → 00
  - hold                   ↔ journal HOLD: cliente −x, transitoria de holds +x
-/
namespace Switch

/-- Cuentas de sistema. Las cuentas de clientes nunca usan estos ids. -/
def holdTransit : AccountId := 0
def fundingSource : AccountId := 1

def isSystem (a : AccountId) : Bool := a == holdTransit || a == fundingSource

inductive Resp where
  | approved            -- 00
  | invalidAmount       -- 13
  | invalidCard         -- 14
  | insufficientFunds   -- 51
  | exceedsLimit        -- 61
  | securityViolation   -- 63 (MAC invalido)
  | duplicateCollision  -- 94 (misma clave, distinta huella)
  | reversed            -- 12 (original que llega despues de su reverso)
  deriving DecidableEq, Repr

def Resp.code : Resp → String
  | .approved => "00"
  | .invalidAmount => "13"
  | .invalidCard => "14"
  | .insufficientFunds => "51"
  | .exceedsLimit => "61"
  | .securityViolation => "63"
  | .duplicateCollision => "94"
  | .reversed => "12"

/-- Clave de idempotencia. `rev = false`: el 0200; `rev = true`: su reverso 0420 (mismo terminal y STAN). -/
structure Key where
  terminal : Nat
  stan : Nat
  rev : Bool
  deriving DecidableEq, Repr

/-- Clave del reverso de una original (M2). -/
def Key.reversal (k : Key) : Key := { k with rev := true }

theorem Key.ne_reversal (k : Key) (h : k.rev = false) : k ≠ k.reversal := by
  intro heq
  have := congrArg Key.rev heq
  simp [Key.reversal, h] at this

theorem Key.reversal_ne (k : Key) (h : k.rev = false) : k.reversal ≠ k :=
  fun heq => Key.ne_reversal k h heq.symm

structure Request where
  key : Key
  fingerprint : Nat
  account : AccountId
  amount : Int
  macValid : Bool
  deriving DecidableEq, Repr

structure Account where
  id : AccountId
  dailyLimit : Int
  deriving DecidableEq, Repr

structure Hold where
  key : Key
  account : AccountId
  amount : Int
  deriving DecidableEq, Repr

structure Processed where
  key : Key
  fingerprint : Nat
  resp : Resp
  deriving DecidableEq, Repr

structure State where
  accounts : List Account
  journals : List Journal
  holds : List Hold
  processed : List Processed
  deriving Repr

def State.init : State := ⟨[], [], [], []⟩

def findAccount (a : AccountId) : List Account → Option Account
  | [] => none
  | acc :: rest => if acc.id = a then some acc else findAccount a rest

def lookupProcessed (k : Key) : List Processed → Option Processed
  | [] => none
  | p :: rest => if p.key = k then some p else lookupProcessed k rest

def heldFor (a : AccountId) : List Hold → Int
  | [] => 0
  | h :: rest => (if h.account = a then h.amount else 0) + heldFor a rest

/-- Saldo disponible: proyeccion del ledger (los holds ya estan descontados como asientos). -/
def available (s : State) (a : AccountId) : Int := balanceOf a s.journals

/-- Saldo contable = disponible + holds activos. -/
def ledgerBalance (s : State) (a : AccountId) : Int := available s a + heldFor a s.holds

/-- En M1 todos los holds son del dia y no hay liberaciones: el consumo diario son los holds. -/
def usedToday (s : State) (a : AccountId) : Int := heldFor a s.holds

def holdJournal (a : AccountId) (amt : Int) : Journal :=
  [⟨a, -amt⟩, ⟨holdTransit, amt⟩]

/-- Decision de negocio, sin idempotencia ni MAC. -/
def decide (s : State) (r : Request) : State × Resp :=
  if r.amount ≤ 0 then (s, .invalidAmount)
  else match findAccount r.account s.accounts with
    | none => (s, .invalidCard)
    | some acc =>
      if isSystem acc.id then (s, .invalidCard)
      else if usedToday s acc.id + r.amount > acc.dailyLimit then (s, .exceedsLimit)
      else if available s acc.id < r.amount then (s, .insufficientFunds)
      else ({ s with
              journals := post s.journals (holdJournal acc.id r.amount),
              holds := ⟨r.key, acc.id, r.amount⟩ :: s.holds }, .approved)

/-- Procesamiento completo de un 0200 tal como lo ve el sistema. -/
def authorize (s : State) (r : Request) : State × Resp :=
  if r.macValid = false then (s, .securityViolation)
  else match lookupProcessed r.key s.processed with
    | some p => (s, if p.fingerprint = r.fingerprint then p.resp else .duplicateCollision)
    | none =>
      let d := decide s r
      ({ d.1 with processed := ⟨r.key, r.fingerprint, d.2⟩ :: d.1.processed }, d.2)

/-- Alta de cuenta (no toca el ledger). -/
def openAccount (s : State) (a : AccountId) (limit : Int) : State :=
  if isSystem a || (findAccount a s.accounts).isSome then s
  else { s with accounts := s.accounts ++ [⟨a, limit⟩] }

/-- Fondeo: journal balanceado contra la cuenta de fondeo. -/
def fund (s : State) (a : AccountId) (amt : Nat) : State :=
  if isSystem a then s
  else { s with journals := post s.journals [⟨a, (amt : Int)⟩, ⟨fundingSource, -(amt : Int)⟩] }

/-! ## Reversos (M2, spec docs/specs/M2-reversos.md)

  Correspondencia con Java (`AuthorizationEngine.reverse`):
  - `r.key`                ↔ clave de la original (terminal, stan, fecha, "0200"); `r.key.reversal` ↔ la del 0420
  - `r.fingerprint`        ↔ huella del reverso calculada como si fuera el 0200
  - lapida                 ↔ fila de processed_message de la original con 12, insertada por el reverso
  - `releaseJournal`       ↔ journal HOLD_RELEASE: transitoria de holds −x, cliente +x
-/

/-- Primer hold con esa clave (a lo sumo hay uno: la clave de la original se procesa una vez). -/
def findHold (k : Key) : List Hold → Option Hold
  | [] => none
  | h :: rest => if h.key = k then some h else findHold k rest

/-- Saca el primer hold con esa clave (el mismo que encuentra `findHold`). -/
def dropHold (k : Key) : List Hold → List Hold
  | [] => []
  | h :: rest => if h.key = k then rest else h :: dropHold k rest

def releaseJournal (a : AccountId) (amt : Int) : Journal :=
  [⟨holdTransit, -amt⟩, ⟨a, amt⟩]

/-- Acuse del reverso (un 0420 es un advice: siempre se responde 00). -/
def revAck (r : Request) : Processed := ⟨r.key.reversal, r.fingerprint, .approved⟩

/-- Lapida: la original queda registrada como reversada antes de llegar. -/
def tombstone (r : Request) : Processed := ⟨r.key, r.fingerprint, .reversed⟩

/-- Procesamiento de un reverso 0420 cuya original tiene la clave `r.key`. -/
def reverse (s : State) (r : Request) : State × Resp :=
  if r.macValid = false then (s, .securityViolation)
  else match lookupProcessed r.key.reversal s.processed with
    | some p => (s, if p.fingerprint = r.fingerprint then p.resp else .duplicateCollision)
    | none =>
      match lookupProcessed r.key s.processed with
      | none => ({ s with processed := tombstone r :: revAck r :: s.processed }, .approved)
      | some o =>
        match findHold r.key s.holds with
        | none => ({ s with processed := revAck r :: s.processed }, .approved)
        | some h =>
          if o.fingerprint = r.fingerprint then
            ({ s with journals := post s.journals (releaseJournal h.account h.amount),
                      holds := dropHold r.key s.holds,
                      processed := revAck r :: s.processed }, .approved)
          else ({ s with processed := revAck r :: s.processed }, .approved)

inductive Op where
  | openAccount (a : AccountId) (limit : Int)
  | fund (a : AccountId) (amt : Nat)
  | auth (r : Request)
  | rev (r : Request)
  deriving Repr

def step (s : State) : Op → State
  | .openAccount a l => openAccount s a l
  | .fund a amt => fund s a amt
  | .auth r => (authorize s r).1
  | .rev r => (reverse s r).1

def run (s : State) (ops : List Op) : State := ops.foldl step s

/-! ## Teorema 1: el ledger siempre suma cero -/

theorem decide_preserves_sum (s : State) (r : Request) (h : ledgerSum s.journals = 0) :
    ledgerSum (decide s r).1.journals = 0 := by
  unfold decide
  split
  · exact h
  · split
    · exact h
    · split
      · exact h
      · split
        · exact h
        · split
          · exact h
          · exact post_preserves_zero _ _ h

theorem authorize_preserves_sum (s : State) (r : Request) (h : ledgerSum s.journals = 0) :
    ledgerSum (authorize s r).1.journals = 0 := by
  unfold authorize
  split
  · exact h
  · split
    · exact h
    · exact decide_preserves_sum s r h

theorem reverse_preserves_sum (s : State) (r : Request) (h : ledgerSum s.journals = 0) :
    ledgerSum (reverse s r).1.journals = 0 := by
  unfold reverse
  split
  · exact h
  · split
    · exact h
    · split
      · exact h
      · split
        · exact h
        · split
          · exact post_preserves_zero _ _ h
          · exact h

theorem step_preserves_sum (s : State) (op : Op) (h : ledgerSum s.journals = 0) :
    ledgerSum (step s op).journals = 0 := by
  cases op with
  | openAccount a l =>
    simp only [step, openAccount]
    split <;> exact h
  | fund a amt =>
    simp only [step, fund]
    split
    · exact h
    · exact post_preserves_zero _ _ h
  | auth r => exact authorize_preserves_sum s r h
  | rev r => exact reverse_preserves_sum s r h

theorem run_preserves_sum (ops : List Op) :
    ∀ s : State, ledgerSum s.journals = 0 → ledgerSum (run s ops).journals = 0 := by
  induction ops with
  | nil => intro s h; exact h
  | cons op rest ih =>
    intro s h
    exact ih (step s op) (step_preserves_sum s op h)

/-- **Teorema 1.** Despues de cualquier secuencia de operaciones, la suma de todos los asientos es 0. -/
theorem ledger_always_balanced (ops : List Op) : ledgerSum (run State.init ops).journals = 0 :=
  run_preserves_sum ops State.init rfl

/-! ## Teorema 2: idempotencia -/

theorem lookupProcessed_head (p : Processed) (rest : List Processed) :
    lookupProcessed p.key (p :: rest) = some p := by
  simp [lookupProcessed]

/-- **Teorema 2.** Procesar dos veces el mismo mensaje no cambia el estado y devuelve la misma respuesta. -/
theorem authorize_idempotent (s : State) (r : Request) :
    authorize (authorize s r).1 r = authorize s r := by
  cases hm : r.macValid with
  | false => simp [authorize, hm]
  | true =>
    cases hl : lookupProcessed r.key s.processed with
    | some p => simp [authorize, hm, hl]
    | none => simp [authorize, hm, hl, lookupProcessed]

/-! ## Teorema 7: un mensaje con MAC invalido no produce efecto -/

/-- **Teorema 7.** Un mensaje con MAC invalido deja el estado exactamente igual. -/
theorem invalid_mac_no_effect (s : State) (r : Request) (h : r.macValid = false) :
    (authorize s r).1 = s ∧ (authorize s r).2 = .securityViolation := by
  simp [authorize, h]

/-! ## Teorema 5: holds y saldo disponible -/

/-- **Teorema 5a.** Saldo disponible = saldo contable − holds activos. -/
theorem available_eq_ledger_minus_holds (s : State) (a : AccountId) :
    available s a = ledgerBalance s a - heldFor a s.holds := by
  simp [ledgerBalance]

/-- Invariante: ninguna cuenta de cliente tiene saldo disponible negativo (no hay sobregiro en M1). -/
def NonNegative (s : State) : Prop := ∀ a, isSystem a = false → available s a ≥ 0

theorem entriesBalanceOf_holdJournal (a b : AccountId) (amt : Int) (hb : isSystem b = false) :
    entriesBalanceOf b (holdJournal a amt) = (if a = b then -amt else 0) := by
  have h0 : holdTransit ≠ b := by
    intro heq; subst heq; simp [isSystem] at hb
  simp [holdJournal, entriesBalanceOf, h0]

theorem decide_nonneg (s : State) (r : Request) (h : NonNegative s) : NonNegative (decide s r).1 := by
  unfold decide
  split
  · exact h
  · split
    · exact h
    · rename_i acc _
      split
      · exact h
      · split
        · exact h
        · split
          · exact h
          · rename_i _ _ _ hfunds
            intro b hb
            have hfunds' : available s acc.id ≥ r.amount := by omega
            have hbal : sumEntries (holdJournal acc.id r.amount) = 0 := by
              simp only [holdJournal, sumEntries]; omega
            simp only [available, post, hbal, ite_true, balanceOf_append]
            simp only [balanceOf, entriesBalanceOf_holdJournal _ _ _ hb]
            have hb0 := h b hb
            simp only [available] at hb0 hfunds'
            by_cases hab : acc.id = b
            · subst hab; simp; omega
            · simp [hab]; omega

theorem authorize_nonneg (s : State) (r : Request) (h : NonNegative s) :
    NonNegative (authorize s r).1 := by
  unfold authorize
  split
  · exact h
  · split
    · exact h
    · intro b hb
      exact decide_nonneg s r h b hb

/-- Invariante auxiliar: ningun hold tiene importe negativo (los crea `decide` con importe > 0). Hace falta para que
    liberar un hold nunca reste disponible. -/
def HoldsNonneg (s : State) : Prop := ∀ h ∈ s.holds, 0 ≤ h.amount

theorem findHold_mem (k : Key) : ∀ (l : List Hold) (h : Hold), findHold k l = some h → h ∈ l
  | [], h, hf => by simp [findHold] at hf
  | x :: rest, h, hf => by
    unfold findHold at hf
    split at hf
    · simp at hf; subst hf; simp
    · exact List.mem_cons_of_mem _ (findHold_mem k rest h hf)

theorem mem_dropHold (k : Key) : ∀ (l : List Hold) (h : Hold), h ∈ dropHold k l → h ∈ l
  | [], h, hm => by simp [dropHold] at hm
  | x :: rest, h, hm => by
    unfold dropHold at hm
    split at hm
    · exact List.mem_cons_of_mem _ hm
    · rcases List.mem_cons.mp hm with he | hr
      · subst he; simp
      · exact List.mem_cons_of_mem _ (mem_dropHold k rest h hr)

theorem releaseJournal_balanced (a : AccountId) (amt : Int) : sumEntries (releaseJournal a amt) = 0 := by
  simp only [releaseJournal, sumEntries]; omega

theorem decide_holds_nonneg (s : State) (r : Request) (h : HoldsNonneg s) : HoldsNonneg (decide s r).1 := by
  unfold decide
  split
  · exact h
  · split
    · exact h
    · split
      · exact h
      · split
        · exact h
        · split
          · exact h
          · intro x hx
            rcases List.mem_cons.mp hx with he | hr
            · subst he; simp only; omega
            · exact h x hr

theorem authorize_holds_nonneg (s : State) (r : Request) (h : HoldsNonneg s) :
    HoldsNonneg (authorize s r).1 := by
  unfold authorize
  split
  · exact h
  · split
    · exact h
    · intro x hx
      exact decide_holds_nonneg s r h x hx

theorem reverse_inv (s : State) (r : Request) (h : NonNegative s) (hh : HoldsNonneg s) :
    NonNegative (reverse s r).1 ∧ HoldsNonneg (reverse s r).1 := by
  cases hm : r.macValid with
  | false => simp [reverse, hm]; exact ⟨h, hh⟩
  | true =>
    cases hr : lookupProcessed r.key.reversal s.processed with
    | some p => simp [reverse, hm, hr]; exact ⟨h, hh⟩
    | none =>
      cases ho : lookupProcessed r.key s.processed with
      | none => simp [reverse, hm, hr, ho]; exact ⟨h, hh⟩
      | some o =>
        cases hf : findHold r.key s.holds with
        | none => simp [reverse, hm, hr, ho, hf]; exact ⟨h, hh⟩
        | some hd =>
          by_cases hfp : o.fingerprint = r.fingerprint
          · simp only [reverse, hm, hr, ho, hf, hfp, if_true, Bool.true_eq_false, if_false]
            have hpos : 0 ≤ hd.amount := hh hd (findHold_mem _ _ _ hf)
            constructor
            · intro b hb
              have h0 : holdTransit ≠ b := by intro heq; subst heq; simp [isSystem] at hb
              have hb0 := h b hb
              simp only [available] at hb0 ⊢
              simp only [post, releaseJournal_balanced, if_true, balanceOf_append]
              simp only [balanceOf, releaseJournal, entriesBalanceOf, h0, if_false]
              by_cases hab : hd.account = b
              · simp [hab]; omega
              · simp [hab]; omega
            · intro x hx; exact hh x (mem_dropHold _ _ _ hx)
          · simp [reverse, hm, hr, ho, hf, hfp]; exact ⟨h, hh⟩

theorem step_holds_nonneg (s : State) (op : Op) (h : NonNegative s) (hh : HoldsNonneg s) :
    HoldsNonneg (step s op) := by
  cases op with
  | openAccount a l => simp only [step, openAccount]; split <;> exact hh
  | fund a amt => simp only [step, fund]; split <;> exact hh
  | auth r => exact authorize_holds_nonneg s r hh
  | rev r => exact (reverse_inv s r h hh).2

theorem step_nonneg (s : State) (op : Op) (h : NonNegative s) (hh : HoldsNonneg s) :
    NonNegative (step s op) := by
  cases op with
  | openAccount a l =>
    simp only [step, openAccount]
    split
    · exact h
    · intro b hb; exact h b hb
  | fund a amt =>
    simp only [step, fund]
    split
    · exact h
    · rename_i ha
      intro b hb
      have hbal : sumEntries [⟨a, (amt : Int)⟩, ⟨fundingSource, -(amt : Int)⟩] = 0 := by
        simp only [sumEntries]; omega
      have h1 : fundingSource ≠ b := by
        intro heq; subst heq; simp [isSystem] at hb
      simp only [available, post, hbal, ite_true, balanceOf_append]
      have hb0 := h b hb
      simp only [available] at hb0
      by_cases hab : a = b
      · subst hab; simp [balanceOf, entriesBalanceOf, h1]; omega
      · simp [balanceOf, entriesBalanceOf, hab, h1]; omega
  | auth r => exact authorize_nonneg s r h
  | rev r => exact (reverse_inv s r h hh).1

/-- **Teorema 5b.** Despues de cualquier secuencia (con reversos), ningun saldo disponible de cliente es negativo. -/
theorem available_never_negative (ops : List Op) : NonNegative (run State.init ops) := by
  suffices ∀ s, NonNegative s → HoldsNonneg s → NonNegative (run s ops) from
    this State.init (by intro a _; simp [available, State.init, balanceOf]) (by intro x hx; simp [State.init] at hx)
  induction ops with
  | nil => intro s h _; exact h
  | cons op rest ih =>
    intro s h hh
    exact ih (step s op) (step_nonneg s op h hh) (step_holds_nonneg s op h hh)

end Switch

namespace Switch

/-! ## Reversos: idempotencia (2'), MAC invalido (7'), reverso antes de la original (3), restauracion (3b) -/

/-- **Teorema 2'.** Procesar dos veces el mismo reverso no cambia el estado y devuelve la misma respuesta. -/
theorem reverse_idempotent (s : State) (r : Request) (hk : r.key.rev = false) :
    reverse (reverse s r).1 r = reverse s r := by
  have hne : r.key ≠ r.key.reversal := Key.ne_reversal r.key hk
  cases hm : r.macValid with
  | false => simp [reverse, hm]
  | true =>
    cases hr : lookupProcessed r.key.reversal s.processed with
    | some p => simp [reverse, hm, hr]
    | none =>
      cases ho : lookupProcessed r.key s.processed with
      | none => simp [reverse, hm, hr, ho, lookupProcessed, tombstone, revAck, hne]
      | some o =>
        cases hf : findHold r.key s.holds with
        | none => simp [reverse, hm, hr, ho, hf, lookupProcessed, revAck]
        | some hd =>
          by_cases hfp : o.fingerprint = r.fingerprint
          · simp [reverse, hm, hr, ho, hf, hfp, lookupProcessed, revAck]
          · simp [reverse, hm, hr, ho, hf, hfp, lookupProcessed, revAck]

/-- **Teorema 7'.** Un reverso con MAC invalido no produce efecto. -/
theorem reverse_invalid_mac_no_effect (s : State) (r : Request) (h : r.macValid = false) :
    (reverse s r).1 = s ∧ (reverse s r).2 = .securityViolation := by
  simp [reverse, h]

/-- **Teorema 3 (reverso antes que la original).** Si el 0420 llega antes que su 0200, el reverso no toca el ledger ni
    los holds, y cuando la original llega se rechaza con 12 sin cambiar nada. -/
theorem reversal_before_original (s : State) (r : Request)
    (hm : r.macValid = true) (hk : r.key.rev = false)
    (hnone : lookupProcessed r.key s.processed = none)
    (hrnone : lookupProcessed r.key.reversal s.processed = none) :
    (reverse s r).1.journals = s.journals ∧ (reverse s r).1.holds = s.holds ∧
      authorize (reverse s r).1 r = ((reverse s r).1, .reversed) := by
  simp [reverse, authorize, hm, hnone, hrnone, lookupProcessed, tombstone, revAck]

/-- Forma de `decide`: o rechaza sin efecto, o aprueba con exactamente un journal HOLD y un hold. -/
theorem decide_cases (s : State) (r : Request) :
    ((decide s r).2 ≠ .approved ∧ (decide s r).1 = s) ∨
    ∃ acc : Account, decide s r =
      ({ s with journals := post s.journals (holdJournal acc.id r.amount),
                holds := ⟨r.key, acc.id, r.amount⟩ :: s.holds }, .approved) := by
  unfold decide
  split
  · left; simp
  · split
    · left; simp
    · rename_i acc _
      split
      · left; simp
      · split
        · left; simp
        · split
          · left; simp
          · right; exact ⟨acc, rfl⟩

theorem holdJournal_balanced (a : AccountId) (amt : Int) : sumEntries (holdJournal a amt) = 0 := by
  simp only [holdJournal, sumEntries]; omega

theorem hold_release_cancel (a b : AccountId) (amt : Int) :
    entriesBalanceOf b (holdJournal a amt) + entriesBalanceOf b (releaseJournal a amt) = 0 := by
  simp only [holdJournal, releaseJournal, entriesBalanceOf]
  by_cases h1 : a = b <;> by_cases h2 : holdTransit = b <;> simp [h1, h2] <;> omega

/-- **Teorema 3b.** Reversar una original aprobada deja todos los saldos (clientes y cuentas de sistema) exactamente
    como estaban antes de la original. -/
theorem reversal_restores_balances (s : State) (r : Request)
    (hm : r.macValid = true) (hk : r.key.rev = false)
    (hnone : lookupProcessed r.key s.processed = none)
    (hrnone : lookupProcessed r.key.reversal s.processed = none)
    (happ : (authorize s r).2 = .approved) :
    ∀ a, available (reverse (authorize s r).1 r).1 a = available s a := by
  have hne : r.key.reversal ≠ r.key := Key.reversal_ne r.key hk
  have hne2 : r.key ≠ r.key.reversal := Key.ne_reversal r.key hk
  intro a
  rcases decide_cases s r with ⟨hno, _⟩ | ⟨acc, hd⟩
  · simp [authorize, hm, hnone] at happ
    exact absurd happ hno
  · have hA : authorize s r =
        ({ s with journals := post s.journals (holdJournal acc.id r.amount),
                  holds := ⟨r.key, acc.id, r.amount⟩ :: s.holds,
                  processed := ⟨r.key, r.fingerprint, .approved⟩ :: s.processed }, .approved) := by
      simp [authorize, hm, hnone, hd]
    rw [hA]
    simp [reverse, hm, lookupProcessed, hne, hne2, hrnone, findHold, available, post, holdJournal_balanced,
      releaseJournal_balanced, balanceOf_append, balanceOf]
    have := hold_release_cancel acc.id a r.amount
    omega

end Switch
