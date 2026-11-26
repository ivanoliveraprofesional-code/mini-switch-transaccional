import Switch.Ledger

/-
  Modelo del issuer-authorizer:
  - M1: retiro (0200) con idempotencia, limite diario y holds.
  - PIN (propuesta A): verificacion con contador de intentos (55 / 75).
  - M2: reversos 0420 totales y parciales (campo 95), reverso antes de la original (lapida) y advices 0120 de STIP
    (hold forzado: la red ya entrego el dinero).

  Correspondencia con Java (`dev.miniswitch.issuer.domain.AuthorizationEngine`):
  - `Request.key`          ↔ IdempotencyKey; `kind` 0 = 0200, 1 = 0420, 2 = 0120 (mismo terminal y STAN)
  - `Request.fingerprint`  ↔ AuthorizationRequest.fingerprint() (el 0420/0120 se calcula como si fuera el 0200)
  - `Request.macValid`     ↔ verificacion de MAC en el gateway (un MAC invalido nunca llega al emisor)
  - `Request.pinOk`        ↔ resultado de la verificacion de PIN en el CDE (PIN ausente = incorrecto)
  - `Request.keep`         ↔ campo 95 del reverso: importe efectivamente dispensado (0 = reverso total)
  - orden de chequeos      ↔ 13 monto → 14 cuenta → PIN (75 / 55) → 61 limite → 51 fondos → 00
  - hold                   ↔ journal HOLD: cliente −x, transitoria de holds +x
-/
namespace Switch

/-- Cuentas de sistema. Las cuentas de clientes nunca usan estos ids. -/
def holdTransit : AccountId := 0
def fundingSource : AccountId := 1

def isSystem (a : AccountId) : Bool := a == holdTransit || a == fundingSource

/-- Intentos fallidos consecutivos de PIN que bloquean la tarjeta. -/
def maxTries : Nat := 3

inductive Resp where
  | approved            -- 00
  | invalidAmount       -- 13
  | invalidCard         -- 14
  | insufficientFunds   -- 51
  | incorrectPin        -- 55
  | exceedsLimit        -- 61
  | securityViolation   -- 63 (MAC invalido)
  | pinTriesExceeded    -- 75
  | duplicateCollision  -- 94 (misma clave, distinta huella)
  | reversed            -- 12 (original que llega despues de su reverso)
  | notFound            -- 25 (no hay hold activo que capturar)
  deriving DecidableEq, Repr

def Resp.code : Resp → String
  | .approved => "00"
  | .invalidAmount => "13"
  | .invalidCard => "14"
  | .insufficientFunds => "51"
  | .incorrectPin => "55"
  | .exceedsLimit => "61"
  | .securityViolation => "63"
  | .pinTriesExceeded => "75"
  | .duplicateCollision => "94"
  | .reversed => "12"
  | .notFound => "25"

/-- Clave de idempotencia. `kind` 0: el 0200; 1: su reverso 0420; 2: su advice 0120 (mismo terminal y STAN). -/
structure Key where
  terminal : Nat
  stan : Nat
  kind : Nat
  deriving DecidableEq, Repr

def Key.reversal (k : Key) : Key := { k with kind := 1 }
def Key.advice (k : Key) : Key := { k with kind := 2 }

theorem Key.ne_reversal (k : Key) (h : k.kind = 0) : k ≠ k.reversal := by
  intro heq; have := congrArg Key.kind heq; simp [Key.reversal, h] at this

theorem Key.ne_advice (k : Key) (h : k.kind = 0) : k ≠ k.advice := by
  intro heq; have := congrArg Key.kind heq; simp [Key.advice, h] at this

theorem Key.reversal_ne_advice (k : Key) : k.reversal ≠ k.advice := by
  intro heq; have := congrArg Key.kind heq; simp [Key.reversal, Key.advice] at this

structure Request where
  key : Key
  fingerprint : Nat
  account : AccountId
  amount : Int
  macValid : Bool
  pinOk : Bool
  keep : Int
  deriving DecidableEq, Repr

/-- Una cuenta = una tarjeta. `hasPin`: tiene PVV cargado; `pinTries`: intentos fallidos consecutivos. -/
structure Account where
  id : AccountId
  dailyLimit : Int
  hasPin : Bool
  pinTries : Nat
  deriving DecidableEq, Repr

/-- `forced`: hold creado por un advice de STIP (la red ya aprobo; el emisor no pudo decidir). -/
structure Hold where
  key : Key
  account : AccountId
  amount : Int
  forced : Bool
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
  /-- Holds ya capturados en clearing (M5): no son plata retenida, pero si consumo del dia para el limite. -/
  settled : List Hold := []
  deriving Repr

def State.init : State := ⟨[], [], [], [], []⟩

def findAccount (a : AccountId) : List Account → Option Account
  | [] => none
  | acc :: rest => if acc.id = a then some acc else findAccount a rest

/-- Cambia el contador de intentos de la primera cuenta con ese id (la misma que encuentra `findAccount`). -/
def setTries (n : Nat) (a : AccountId) : List Account → List Account
  | [] => []
  | acc :: rest => if acc.id = a then { acc with pinTries := n } :: rest else acc :: setTries n a rest

def lookupProcessed (k : Key) : List Processed → Option Processed
  | [] => none
  | p :: rest => if p.key = k then some p else lookupProcessed k rest

def heldFor (a : AccountId) : List Hold → Int
  | [] => 0
  | h :: rest => (if h.account = a then h.amount else 0) + heldFor a rest

/-- Holds forzados por STIP de una cuenta: el riesgo que la red asumio sin el emisor. -/
def forcedFor (a : AccountId) : List Hold → Int
  | [] => 0
  | h :: rest => (if h.account = a ∧ h.forced = true then h.amount else 0) + forcedFor a rest

/-- Saldo disponible: proyeccion del ledger (los holds ya estan descontados como asientos). -/
def available (s : State) (a : AccountId) : Int := balanceOf a s.journals

/-- Saldo contable = disponible + holds activos. -/
def ledgerBalance (s : State) (a : AccountId) : Int := available s a + heldFor a s.holds

/-- Consumo del dia: todos los holds activos (incluidos los forzados y lo que quedo de un reverso parcial). -/
def usedToday (s : State) (a : AccountId) : Int := heldFor a s.holds + heldFor a s.settled

def holdJournal (a : AccountId) (amt : Int) : Journal :=
  [⟨a, -amt⟩, ⟨holdTransit, amt⟩]

def releaseJournal (a : AccountId) (amt : Int) : Journal :=
  [⟨holdTransit, -amt⟩, ⟨a, amt⟩]

/-- PIN correcto: se resetea el contador (si la tarjeta tiene PIN). -/
def pinOkState (s : State) (acc : Account) : State :=
  if acc.hasPin = true then { s with accounts := setTries 0 acc.id s.accounts } else s

/-- Decision de negocio, sin idempotencia ni MAC. -/
def decide (s : State) (r : Request) : State × Resp :=
  if r.amount ≤ 0 then (s, .invalidAmount)
  else match findAccount r.account s.accounts with
    | none => (s, .invalidCard)
    | some acc =>
      if isSystem acc.id then (s, .invalidCard)
      else if acc.hasPin = true ∧ maxTries ≤ acc.pinTries then (s, .pinTriesExceeded)
      else if acc.hasPin = true ∧ r.pinOk = false then
        ({ s with accounts := setTries (acc.pinTries + 1) acc.id s.accounts },
         if maxTries ≤ acc.pinTries + 1 then .pinTriesExceeded else .incorrectPin)
      else if usedToday (pinOkState s acc) acc.id + r.amount > acc.dailyLimit then
        (pinOkState s acc, .exceedsLimit)
      else if available (pinOkState s acc) acc.id < r.amount then (pinOkState s acc, .insufficientFunds)
      else ({ pinOkState s acc with
              journals := post (pinOkState s acc).journals (holdJournal acc.id r.amount),
              holds := ⟨r.key, acc.id, r.amount, false⟩ :: (pinOkState s acc).holds }, .approved)

/-- Procesamiento completo de un 0200 tal como lo ve el sistema. -/
def authorize (s : State) (r : Request) : State × Resp :=
  if r.macValid = false then (s, .securityViolation)
  else match lookupProcessed r.key s.processed with
    | some p => (s, if p.fingerprint = r.fingerprint then p.resp else .duplicateCollision)
    | none =>
      let d := decide s r
      ({ d.1 with processed := ⟨r.key, r.fingerprint, d.2⟩ :: d.1.processed }, d.2)

/-- Alta de cuenta (no toca el ledger). -/
def openAccount (s : State) (a : AccountId) (limit : Int) (pin : Bool) : State :=
  if isSystem a || (findAccount a s.accounts).isSome then s
  else { s with accounts := s.accounts ++ [⟨a, limit, pin, 0⟩] }

/-- Fondeo: journal balanceado contra la cuenta de fondeo. -/
def fund (s : State) (a : AccountId) (amt : Nat) : State :=
  if isSystem a then s
  else { s with journals := post s.journals [⟨a, (amt : Int)⟩, ⟨fundingSource, -(amt : Int)⟩] }

/-- Asiento del credito de un deposito QR verificado (M3). La caja de las terminales se abstrae con la fuente externa
    `fundingSource` (en Java es SYS-ATM-CASH): la comparacion Java == Lean es sobre clientes y la suma del ledger. -/
def creditJournal (a : AccountId) (amt : Int) : Journal := [⟨a, amt⟩, ⟨fundingSource, -amt⟩]

/-- Decision del credito (0220, spec M3): 13 → 14 → asiento. Sin limite diario ni fondos: entra dinero. -/
def decideCredit (s : State) (r : Request) : State × Resp :=
  if r.amount ≤ 0 then (s, .invalidAmount)
  else match findAccount r.account s.accounts with
    | none => (s, .invalidCard)
    | some acc =>
      if isSystem acc.id then (s, .invalidCard)
      else ({ s with journals := post s.journals (creditJournal acc.id r.amount) }, .approved)

/-- Credito con idempotencia: misma clave y misma huella ⇒ misma respuesta; distinta huella ⇒ 94 sin efecto. -/
def credit (s : State) (r : Request) : State × Resp :=
  match lookupProcessed r.key s.processed with
  | some p => (s, if p.fingerprint = r.fingerprint then p.resp else .duplicateCollision)
  | none =>
    let d := decideCredit s r
    ({ d.1 with processed := ⟨r.key, r.fingerprint, d.2⟩ :: d.1.processed }, d.2)

/-! ## Reversos (M2) -/

/-- Primer hold con esa clave (a lo sumo hay uno: la clave de la original se procesa una vez). -/
def findHold (k : Key) : List Hold → Option Hold
  | [] => none
  | h :: rest => if h.key = k then some h else findHold k rest

/-- Nuevo importe del primer hold con esa clave (el mismo que encuentra `findHold`). 0 = liberado del todo. -/
def setHoldAmount (k : Key) (v : Int) : List Hold → List Hold
  | [] => []
  | h :: rest => if h.key = k then { h with amount := v } :: rest else h :: setHoldAmount k v rest

/-- Acuse del reverso (un 0420 es un advice: siempre se responde 00). -/
def revAck (r : Request) : Processed := ⟨r.key.reversal, r.fingerprint, .approved⟩

/-- Lapida: la original queda registrada como reversada antes de llegar. -/
def tombstone (r : Request) : Processed := ⟨r.key, r.fingerprint, .reversed⟩

/-- Reverso 0420 de la original `r.key`. `r.keep` = importe dispensado (campo 95; 0 = reverso total). -/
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
          if o.fingerprint = r.fingerprint ∧ 0 ≤ r.keep ∧ r.keep < h.amount then
            ({ s with journals := post s.journals (releaseJournal h.account (h.amount - r.keep)),
                      holds := setHoldAmount r.key r.keep s.holds,
                      processed := revAck r :: s.processed }, .approved)
          else ({ s with processed := revAck r :: s.processed }, .approved)

/-! ## Advices 0120 de STIP (M2) -/

def advAck (r : Request) : Processed := ⟨r.key.advice, r.fingerprint, .approved⟩

/-- La original queda registrada como aprobada por STIP: si llega tarde, se devuelve esa respuesta sin efecto. -/
def standIn (r : Request) : Processed := ⟨r.key, r.fingerprint, .approved⟩

def forcedHold (s : State) (r : Request) (a : AccountId) (procs : List Processed) : State :=
  { s with journals := post s.journals (holdJournal a r.amount),
           holds := ⟨r.key, a, r.amount, true⟩ :: s.holds,
           processed := procs }

/-- Advice 0120: el router aprobo en nombre del emisor (STIP). El emisor registra el hold sin chequear limite ni
    fondos (la red ya entrego el dinero), salvo que la original ya este aprobada o reversada. -/
def advise (s : State) (r : Request) : State × Resp :=
  match lookupProcessed r.key.advice s.processed with
  | some p => (s, if p.fingerprint = r.fingerprint then p.resp else .duplicateCollision)
  | none =>
    match findAccount r.account s.accounts with
    | none => ({ s with processed := advAck r :: s.processed }, .approved)
    | some acc =>
      if isSystem acc.id = true ∨ r.amount ≤ 0 then ({ s with processed := advAck r :: s.processed }, .approved)
      else match lookupProcessed r.key s.processed with
        | none => (forcedHold s r acc.id (standIn r :: advAck r :: s.processed), .approved)
        | some o =>
          if o.resp = .approved ∨ o.resp = .reversed then
            ({ s with processed := advAck r :: s.processed }, .approved)
          else (forcedHold s r acc.id (advAck r :: s.processed), .approved)

/-! ## Clearing (M5): captura de holds -/

def Key.capture (k : Key) : Key := { k with kind := 4 }

/-- La transitoria de holds paga a la liquidacion con la red (en Java SYS-SETTLEMENT; en el modelo, la fuente externa
    `fundingSource`). El cliente no cambia: ya se le desconto al retener. -/
def captureJournal (amt : Int) : Journal := [⟨holdTransit, -amt⟩, ⟨fundingSource, amt⟩]

/-- Quita el primer hold con esa clave (el mismo que encuentra `findHold`). -/
def removeHold (k : Key) : List Hold → List Hold
  | [] => []
  | h :: rest => if h.key = k then rest else h :: removeHold k rest

/-- Captura del hold de la original `k` (clearing). Sin hold activo (inexistente, o liberado por un reverso total: queda
    con importe 0): 25 sin efecto. Un hold
    forzado por STIP que la cuenta no cubre no se captura (51): queda como exposicion para conciliacion y se reintenta.
    Idempotente: la clave `k.capture` queda registrada al capturar. -/
def capture (s : State) (k : Key) : State × Resp :=
  match lookupProcessed k.capture s.processed with
  | some p => (s, p.resp)
  | none =>
    match findHold k s.holds with
    | none => (s, .notFound)
    | some h =>
      if h.amount ≤ 0 ∨ (h.forced = true ∧ available s h.account + forcedFor h.account s.holds - h.amount < 0) then
        (s, if h.amount ≤ 0 then .notFound else .insufficientFunds)
      else ({ s with journals := post s.journals (captureJournal h.amount),
                     holds := removeHold k s.holds,
                     settled := h :: s.settled,
                     processed := ⟨k.capture, 0, .approved⟩ :: s.processed }, .approved)

inductive Op where
  | openAccount (a : AccountId) (limit : Int) (pin : Bool)
  | fund (a : AccountId) (amt : Nat)
  | auth (r : Request)
  | rev (r : Request)
  | adv (r : Request)
  | credit (r : Request)
  | capture (k : Key)
  deriving Repr

def step (s : State) : Op → State
  | .openAccount a l p => openAccount s a l p
  | .fund a amt => fund s a amt
  | .auth r => (authorize s r).1
  | .rev r => (reverse s r).1
  | .adv r => (advise s r).1
  | .credit r => (credit s r).1
  | .capture k => (capture s k).1

def run (s : State) (ops : List Op) : State := ops.foldl step s

/-! ## Lemas basicos -/

theorem lookupProcessed_head (p : Processed) (rest : List Processed) :
    lookupProcessed p.key (p :: rest) = some p := by
  simp [lookupProcessed]

theorem pinOkState_journals (s : State) (acc : Account) : (pinOkState s acc).journals = s.journals := by
  unfold pinOkState; split <;> rfl

theorem pinOkState_holds (s : State) (acc : Account) : (pinOkState s acc).holds = s.holds := by
  unfold pinOkState; split <;> rfl

theorem holdJournal_balanced (a : AccountId) (amt : Int) : sumEntries (holdJournal a amt) = 0 := by
  simp only [holdJournal, sumEntries]; omega

theorem releaseJournal_balanced (a : AccountId) (amt : Int) : sumEntries (releaseJournal a amt) = 0 := by
  simp only [releaseJournal, sumEntries]; omega

theorem post_hold (l : List Journal) (a : AccountId) (amt : Int) :
    post l (holdJournal a amt) = l ++ [holdJournal a amt] := by
  simp [post, holdJournal_balanced]

theorem post_release (l : List Journal) (a : AccountId) (amt : Int) :
    post l (releaseJournal a amt) = l ++ [releaseJournal a amt] := by
  simp [post, releaseJournal_balanced]

theorem holdTransit_ne (b : AccountId) (hb : isSystem b = false) : holdTransit ≠ b := by
  intro heq; subst heq; simp [isSystem] at hb

theorem entriesBalanceOf_holdJournal (a b : AccountId) (amt : Int) (hb : isSystem b = false) :
    entriesBalanceOf b (holdJournal a amt) = (if a = b then -amt else 0) := by
  simp [holdJournal, entriesBalanceOf, holdTransit_ne b hb]

theorem entriesBalanceOf_releaseJournal (a b : AccountId) (amt : Int) (hb : isSystem b = false) :
    entriesBalanceOf b (releaseJournal a amt) = (if a = b then amt else 0) := by
  simp [releaseJournal, entriesBalanceOf, holdTransit_ne b hb]

theorem hold_release_cancel (a b : AccountId) (amt : Int) :
    entriesBalanceOf b (holdJournal a amt) + entriesBalanceOf b (releaseJournal a amt) = 0 := by
  simp only [holdJournal, releaseJournal, entriesBalanceOf]
  by_cases h1 : a = b <;> by_cases h2 : holdTransit = b <;> simp [h1, h2] <;> omega

/-- Forma de `decide`: o rechaza sin tocar ledger ni holds, o aprueba con exactamente un journal HOLD y un hold
    no forzado, habiendo controlado fondos. -/
theorem decide_cases (s : State) (r : Request) :
    ((decide s r).2 ≠ .approved ∧ (decide s r).1.journals = s.journals ∧ (decide s r).1.holds = s.holds) ∨
    ∃ (acc : Account) (accs : List Account),
      decide s r = ({ s with accounts := accs, journals := post s.journals (holdJournal acc.id r.amount),
                             holds := ⟨r.key, acc.id, r.amount, false⟩ :: s.holds }, .approved) ∧
      isSystem acc.id = false ∧ 0 < r.amount ∧ r.amount ≤ available s acc.id ∧
      findAccount r.account s.accounts = some acc := by
  unfold decide
  split
  · left; simp
  · rename_i hamt
    split
    · left; simp
    · rename_i acc hfind
      split
      · left; simp
      · rename_i hsys
        split
        · left; simp
        · split
          · left; refine ⟨?_, rfl, rfl⟩; split <;> simp
          · split
            · left; simp [pinOkState_journals, pinOkState_holds]
            · split
              · left; simp [pinOkState_journals, pinOkState_holds]
              · rename_i _ _ _ hfunds
                right
                refine ⟨acc, (pinOkState s acc).accounts, ?_, ?_, ?_, ?_, hfind⟩
                · simp only [pinOkState_journals, pinOkState_holds]
                  unfold pinOkState; split <;> rfl
                · simpa using hsys
                · omega
                · simp only [available, pinOkState_journals] at hfunds ⊢; omega

theorem authorize_cases (s : State) (r : Request) :
    ((authorize s r).1.journals = s.journals ∧ (authorize s r).1.holds = s.holds) ∨
    ((authorize s r).1.journals = (decide s r).1.journals ∧ (authorize s r).1.holds = (decide s r).1.holds) := by
  unfold authorize
  split
  · left; exact ⟨rfl, rfl⟩
  · split
    · left; exact ⟨rfl, rfl⟩
    · right; exact ⟨rfl, rfl⟩

/-! ## Teorema 1: el ledger siempre suma cero -/

theorem decide_preserves_sum (s : State) (r : Request) (h : ledgerSum s.journals = 0) :
    ledgerSum (decide s r).1.journals = 0 := by
  rcases decide_cases s r with ⟨_, hj, _⟩ | ⟨acc, accs, hd, _⟩
  · rw [hj]; exact h
  · rw [hd]; exact post_preserves_zero _ _ h

theorem authorize_preserves_sum (s : State) (r : Request) (h : ledgerSum s.journals = 0) :
    ledgerSum (authorize s r).1.journals = 0 := by
  rcases authorize_cases s r with ⟨hj, _⟩ | ⟨hj, _⟩
  · rw [hj]; exact h
  · rw [hj]; exact decide_preserves_sum s r h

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

theorem advise_preserves_sum (s : State) (r : Request) (h : ledgerSum s.journals = 0) :
    ledgerSum (advise s r).1.journals = 0 := by
  unfold advise
  split
  · exact h
  · split
    · exact h
    · split
      · exact h
      · split
        · exact post_preserves_zero _ _ h
        · split
          · exact h
          · exact post_preserves_zero _ _ h

theorem creditJournal_balanced (a : AccountId) (amt : Int) : sumEntries (creditJournal a amt) = 0 := by
  simp only [creditJournal, sumEntries]; omega

theorem decideCredit_preserves_sum (s : State) (r : Request) (h : ledgerSum s.journals = 0) :
    ledgerSum (decideCredit s r).1.journals = 0 := by
  unfold decideCredit
  split
  · exact h
  · split
    · exact h
    · split
      · exact h
      · exact post_preserves_zero _ _ h

theorem credit_preserves_sum (s : State) (r : Request) (h : ledgerSum s.journals = 0) :
    ledgerSum (credit s r).1.journals = 0 := by
  unfold credit
  split
  · exact h
  · exact decideCredit_preserves_sum s r h

theorem captureJournal_balanced (amt : Int) : sumEntries (captureJournal amt) = 0 := by
  simp only [captureJournal, sumEntries]; omega

theorem capture_preserves_sum (s : State) (k : Key) (h : ledgerSum s.journals = 0) :
    ledgerSum (capture s k).1.journals = 0 := by
  unfold capture
  split
  · exact h
  · split
    · exact h
    · split
      · exact h
      · exact post_preserves_zero _ _ h

theorem step_preserves_sum (s : State) (op : Op) (h : ledgerSum s.journals = 0) :
    ledgerSum (step s op).journals = 0 := by
  cases op with
  | openAccount a l p => simp only [step, openAccount]; split <;> exact h
  | fund a amt =>
    simp only [step, fund]
    split
    · exact h
    · exact post_preserves_zero _ _ h
  | auth r => exact authorize_preserves_sum s r h
  | rev r => exact reverse_preserves_sum s r h
  | adv r => exact advise_preserves_sum s r h
  | credit r => exact credit_preserves_sum s r h
  | capture k => exact capture_preserves_sum s k h

theorem run_preserves_sum (ops : List Op) :
    ∀ s : State, ledgerSum s.journals = 0 → ledgerSum (run s ops).journals = 0 := by
  induction ops with
  | nil => intro s h; exact h
  | cons op rest ih => intro s h; exact ih (step s op) (step_preserves_sum s op h)

/-- **Teorema 1.** Despues de cualquier secuencia (autorizaciones, PIN, reversos, advices), la suma de todos los
    asientos es 0. -/
theorem ledger_always_balanced (ops : List Op) : ledgerSum (run State.init ops).journals = 0 :=
  run_preserves_sum ops State.init rfl

/-! ## Teorema 2: idempotencia (0200, 0420 y 0120) -/

/-- **Teorema 2.** Procesar dos veces el mismo 0200 no cambia el estado y devuelve la misma respuesta. -/
theorem authorize_idempotent (s : State) (r : Request) :
    authorize (authorize s r).1 r = authorize s r := by
  cases hm : r.macValid with
  | false => simp [authorize, hm]
  | true =>
    cases hl : lookupProcessed r.key s.processed with
    | some p => simp [authorize, hm, hl]
    | none => simp [authorize, hm, hl, lookupProcessed]

/-- **Teorema 2'.** Procesar dos veces el mismo reverso no cambia el estado y devuelve la misma respuesta. -/
theorem reverse_idempotent (s : State) (r : Request) (hk : r.key.kind = 0) :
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
          by_cases hc : o.fingerprint = r.fingerprint ∧ 0 ≤ r.keep ∧ r.keep < hd.amount
          · simp [reverse, hm, hr, ho, hf, hc, lookupProcessed, revAck]
          · simp [reverse, hm, hr, ho, hf, hc, lookupProcessed, revAck]

/-- **Teorema 2''.** Procesar dos veces el mismo advice 0120 no cambia el estado (un solo hold forzado). -/
theorem advise_idempotent (s : State) (r : Request) (hk : r.key.kind = 0) :
    advise (advise s r).1 r = advise s r := by
  have hne : r.key ≠ r.key.advice := Key.ne_advice r.key hk
  cases hr : lookupProcessed r.key.advice s.processed with
  | some p => simp [advise, hr]
  | none =>
    cases hacc : findAccount r.account s.accounts with
    | none => simp [advise, hr, hacc, lookupProcessed, advAck]
    | some acc =>
      by_cases hc : isSystem acc.id = true ∨ r.amount ≤ 0
      · simp [advise, hr, hacc, hc, lookupProcessed, advAck]
      · cases ho : lookupProcessed r.key s.processed with
        | none => simp [advise, hr, hacc, hc, ho, forcedHold, lookupProcessed, advAck, standIn, hne]
        | some o =>
          by_cases hs : o.resp = .approved ∨ o.resp = .reversed
          · simp [advise, hr, hacc, hc, ho, hs, lookupProcessed, advAck]
          · simp [advise, hr, hacc, hc, ho, hs, forcedHold, lookupProcessed, advAck]

/-! ## Teorema 7: un mensaje con MAC invalido no produce efecto -/

/-- **Teorema 7.** Un 0200 con MAC invalido deja el estado exactamente igual. -/
theorem invalid_mac_no_effect (s : State) (r : Request) (h : r.macValid = false) :
    (authorize s r).1 = s ∧ (authorize s r).2 = .securityViolation := by
  simp [authorize, h]

/-- **Teorema 7'.** Un reverso con MAC invalido no produce efecto. -/
theorem reverse_invalid_mac_no_effect (s : State) (r : Request) (h : r.macValid = false) :
    (reverse s r).1 = s ∧ (reverse s r).2 = .securityViolation := by
  simp [reverse, h]

/-! ## PIN -/

/-- **Teorema PIN.** Con la tarjeta bloqueada por intentos, toda autorizacion se rechaza con 75 sin mover dinero
    (ni siquiera con el PIN correcto). -/
theorem pin_blocked_no_money (s : State) (r : Request) (acc : Account) (hpos : 0 < r.amount)
    (hacc : findAccount r.account s.accounts = some acc) (hsys : isSystem acc.id = false)
    (hpin : acc.hasPin = true) (htries : maxTries ≤ acc.pinTries) :
    decide s r = (s, .pinTriesExceeded) := by
  have : ¬ r.amount ≤ 0 := by omega
  simp [decide, this, hacc, hsys, hpin, htries]

/-! ## Teorema 5: holds y saldo disponible -/

/-- **Teorema 5a.** Saldo disponible = saldo contable − holds activos. -/
theorem available_eq_ledger_minus_holds (s : State) (a : AccountId) :
    available s a = ledgerBalance s a - heldFor a s.holds := by
  simp [ledgerBalance]

/-- Invariante: el disponible de un cliente nunca baja de menos su exposicion STIP (holds forzados). Sin STIP,
    `forcedFor = 0` y el disponible nunca es negativo. -/
def NonNegative (s : State) : Prop := ∀ a, isSystem a = false → available s a + forcedFor a s.holds ≥ 0

/-- Invariante auxiliar: ningun hold tiene importe negativo. -/
def HoldsNonneg (s : State) : Prop := ∀ h ∈ s.holds, 0 ≤ h.amount

theorem forcedFor_nonneg (a : AccountId) : ∀ l : List Hold, (∀ h ∈ l, 0 ≤ h.amount) → 0 ≤ forcedFor a l
  | [], _ => by simp [forcedFor]
  | x :: rest, hl => by
    have hx := hl x (by simp)
    have ih := forcedFor_nonneg a rest (fun h hm => hl h (List.mem_cons_of_mem _ hm))
    simp only [forcedFor]; split <;> omega

theorem findHold_mem (k : Key) : ∀ (l : List Hold) (h : Hold), findHold k l = some h → h ∈ l
  | [], h, hf => by simp [findHold] at hf
  | x :: rest, h, hf => by
    unfold findHold at hf
    split at hf
    · simp at hf; subst hf; simp
    · exact List.mem_cons_of_mem _ (findHold_mem k rest h hf)

theorem mem_setHoldAmount (k : Key) (v : Int) :
    ∀ (l : List Hold) (h : Hold), h ∈ setHoldAmount k v l → h ∈ l ∨ h.amount = v
  | [], h, hm => by simp [setHoldAmount] at hm
  | x :: rest, h, hm => by
    unfold setHoldAmount at hm
    split at hm
    · rcases List.mem_cons.mp hm with he | hr
      · right; subst he; rfl
      · left; exact List.mem_cons_of_mem _ hr
    · rcases List.mem_cons.mp hm with he | hr
      · left; subst he; simp
      · rcases mem_setHoldAmount k v rest h hr with h1 | h2
        · left; exact List.mem_cons_of_mem _ h1
        · right; exact h2

/-- Cambiar el importe del hold encontrado mueve la exposicion forzada exactamente en la diferencia. -/
theorem forcedFor_setHoldAmount (k : Key) (v : Int) (a : AccountId) :
    ∀ (l : List Hold) (h : Hold), findHold k l = some h →
      forcedFor a (setHoldAmount k v l) =
        forcedFor a l - (if h.account = a ∧ h.forced = true then h.amount - v else 0)
  | [], h, hf => by simp [findHold] at hf
  | x :: rest, h, hf => by
    unfold findHold at hf
    by_cases hk : x.key = k
    · simp [hk] at hf; subst hf
      simp only [setHoldAmount, hk, ite_true, forcedFor]
      by_cases h1 : x.account = a <;> by_cases h2 : x.forced = true <;> simp [h1, h2] <;> omega
    · simp [hk] at hf
      have ih := forcedFor_setHoldAmount k v a rest h hf
      simp only [setHoldAmount, hk, ite_false, forcedFor, ih]
      omega

theorem decide_holds_nonneg (s : State) (r : Request) (h : HoldsNonneg s) : HoldsNonneg (decide s r).1 := by
  rcases decide_cases s r with ⟨_, _, hh⟩ | ⟨acc, accs, hd, _, hpos, _⟩
  · intro x hx; rw [hh] at hx; exact h x hx
  · rw [hd]; intro x hx
    rcases List.mem_cons.mp hx with he | hr
    · subst he; simp only; omega
    · exact h x hr

theorem decide_nonneg (s : State) (r : Request) (h : NonNegative s) (hh : HoldsNonneg s) :
    NonNegative (decide s r).1 := by
  rcases decide_cases s r with ⟨_, hj, hho⟩ | ⟨acc, accs, hd, hsys, hpos, hfunds⟩
  · intro b hb; simp only [available, hj, hho]; exact h b hb
  · rw [hd]; intro b hb
    have hb0 := h b hb
    have hf0 := forcedFor_nonneg b s.holds hh
    simp only [available] at hb0 hfunds ⊢
    simp only [post_hold, balanceOf_append, balanceOf, entriesBalanceOf_holdJournal _ _ _ hb, forcedFor]
    by_cases hab : acc.id = b
    · subst hab; simp; omega
    · simp [hab]; omega

theorem authorize_inv (s : State) (r : Request) (h : NonNegative s) (hh : HoldsNonneg s) :
    NonNegative (authorize s r).1 ∧ HoldsNonneg (authorize s r).1 := by
  rcases authorize_cases s r with ⟨hj, hho⟩ | ⟨hj, hho⟩
  · constructor
    · intro b hb; simp only [available, hj, hho]; exact h b hb
    · intro x hx; rw [hho] at hx; exact hh x hx
  · constructor
    · intro b hb
      have := decide_nonneg s r h hh b hb
      simp only [available, hj, hho] at this ⊢; exact this
    · intro x hx; rw [hho] at hx; exact decide_holds_nonneg s r hh x hx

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
          by_cases hc : o.fingerprint = r.fingerprint ∧ 0 ≤ r.keep ∧ r.keep < hd.amount
          · simp only [reverse, hm, hr, ho, hf, hc, and_self, ite_true, Bool.true_eq_false, ite_false]
            obtain ⟨_, hk0, hklt⟩ := hc
            constructor
            · intro b hb
              have hb0 := h b hb
              simp only [available] at hb0 ⊢
              rw [forcedFor_setHoldAmount r.key r.keep b s.holds hd hf]
              simp only [post_release, balanceOf_append, balanceOf, entriesBalanceOf_releaseJournal _ _ _ hb]
              by_cases hab : hd.account = b
              · by_cases hfo : hd.forced = true
                · simp [hab, hfo]; omega
                · simp [hab, hfo]; omega
              · simp [hab]; omega
            · intro x hx
              rcases mem_setHoldAmount r.key r.keep s.holds x hx with h1 | h2
              · exact hh x h1
              · omega
          · simp [reverse, hm, hr, ho, hf, hc]; exact ⟨h, hh⟩

theorem advise_inv (s : State) (r : Request) (h : NonNegative s) (hh : HoldsNonneg s) :
    NonNegative (advise s r).1 ∧ HoldsNonneg (advise s r).1 := by
  -- Un hold forzado baja el disponible y sube la exposicion forzada en el mismo importe.
  have forced_ok : ∀ (a : AccountId) (procs : List Processed), 0 < r.amount →
      NonNegative (forcedHold s r a procs) ∧ HoldsNonneg (forcedHold s r a procs) := by
    intro a procs hpos
    constructor
    · intro b hb
      have hb0 := h b hb
      simp only [available] at hb0
      simp only [forcedHold, available, post_hold, balanceOf_append, balanceOf,
        entriesBalanceOf_holdJournal _ _ _ hb, forcedFor]
      by_cases hab : a = b
      · subst hab; simp; omega
      · simp [hab]; omega
    · intro x hx
      simp only [forcedHold] at hx
      rcases List.mem_cons.mp hx with he | hr
      · subst he; simp only; omega
      · exact hh x hr
  unfold advise
  split
  · exact ⟨h, hh⟩
  · split
    · exact ⟨h, hh⟩
    · split
      · exact ⟨h, hh⟩
      · rename_i hc
        have hpos : 0 < r.amount := by
          have : ¬ r.amount ≤ 0 := fun hle => hc (Or.inr hle)
          omega
        split
        · exact forced_ok _ _ hpos
        · split
          · exact ⟨h, hh⟩
          · exact forced_ok _ _ hpos

theorem decideCredit_inv (s : State) (r : Request) (h : NonNegative s) (hh : HoldsNonneg s) :
    NonNegative (decideCredit s r).1 ∧ HoldsNonneg (decideCredit s r).1 := by
  unfold decideCredit
  split
  · exact ⟨h, hh⟩
  · rename_i hamt
    split
    · exact ⟨h, hh⟩
    · rename_i acc _
      split
      · exact ⟨h, hh⟩
      · refine ⟨?_, hh⟩
        intro b hb
        have h1 : fundingSource ≠ b := by
          intro heq; subst heq; simp [isSystem] at hb
        simp only [available, post, creditJournal_balanced, ite_true, balanceOf_append]
        have hb0 := h b hb
        simp only [available] at hb0
        by_cases hab : acc.id = b
        · subst hab; simp [creditJournal, balanceOf, entriesBalanceOf, h1]; omega
        · simp [creditJournal, balanceOf, entriesBalanceOf, hab, h1]; omega

theorem credit_inv (s : State) (r : Request) (h : NonNegative s) (hh : HoldsNonneg s) :
    NonNegative (credit s r).1 ∧ HoldsNonneg (credit s r).1 := by
  unfold credit
  split
  · exact ⟨h, hh⟩
  · exact decideCredit_inv s r h hh

theorem entriesBalanceOf_captureJournal (b : AccountId) (amt : Int) (hb : isSystem b = false) :
    entriesBalanceOf b (captureJournal amt) = 0 := by
  have h1 : fundingSource ≠ b := by
    intro heq; subst heq; simp [isSystem] at hb
  simp [captureJournal, entriesBalanceOf, holdTransit_ne b hb, h1]

theorem mem_removeHold (k : Key) : ∀ (l : List Hold) (h : Hold), h ∈ removeHold k l → h ∈ l
  | [], h, hm => by simp [removeHold] at hm
  | x :: rest, h, hm => by
    unfold removeHold at hm
    split at hm
    · exact List.mem_cons_of_mem _ hm
    · rcases List.mem_cons.mp hm with he | hr
      · subst he; simp
      · exact List.mem_cons_of_mem _ (mem_removeHold k rest h hr)

/-- Quitar el hold encontrado baja la exposicion forzada exactamente en su importe (si era forzado y de esa cuenta). -/
theorem forcedFor_removeHold (k : Key) (a : AccountId) :
    ∀ (l : List Hold) (h : Hold), findHold k l = some h →
      forcedFor a (removeHold k l) = forcedFor a l - (if h.account = a ∧ h.forced = true then h.amount else 0)
  | [], h, hf => by simp [findHold] at hf
  | x :: rest, h, hf => by
    unfold findHold at hf
    by_cases hk : x.key = k
    · simp [hk] at hf; subst hf
      simp only [removeHold, hk, ite_true, forcedFor]
      by_cases h1 : x.account = a <;> by_cases h2 : x.forced = true <;> simp [h1, h2] <;> omega
    · simp [hk] at hf
      have ih := forcedFor_removeHold k a rest h hf
      simp only [removeHold, hk, ite_false, forcedFor, ih]
      omega

/-- La captura no cambia el disponible de ningun cliente: solo mueve plata entre cuentas de sistema. -/
theorem capture_available (s : State) (k : Key) (b : AccountId) (hb : isSystem b = false) :
    available (capture s k).1 b = available s b := by
  unfold capture
  split
  · rfl
  · split
    · rfl
    · split
      · rfl
      · simp only [available, post, captureJournal_balanced, ite_true, balanceOf_append]
        simp [balanceOf, entriesBalanceOf_captureJournal b _ hb]

theorem capture_inv (s : State) (k : Key) (h : NonNegative s) (hh : HoldsNonneg s) :
    NonNegative (capture s k).1 ∧ HoldsNonneg (capture s k).1 := by
  unfold capture
  split
  · exact ⟨h, hh⟩
  · split
    · exact ⟨h, hh⟩
    · rename_i hold hf
      split
      · exact ⟨h, hh⟩
      · rename_i hcov
        refine ⟨?_, fun x hx => hh x (mem_removeHold k s.holds x hx)⟩
        intro b hb
        have hb0 := h b hb
        simp only [available] at hb0 hcov ⊢
        simp only [post, captureJournal_balanced, ite_true, balanceOf_append]
        rw [forcedFor_removeHold k b s.holds hold hf]
        have hz : balanceOf b [captureJournal hold.amount] = 0 := by
          simp [balanceOf, entriesBalanceOf_captureJournal b _ hb]
        rw [hz]
        by_cases hab : hold.account = b ∧ hold.forced = true
        · obtain ⟨hacc, hfor⟩ := hab
          subst hacc
          simp [hfor] at hcov
          simp [hfor]
          omega
        · simp [hab]; omega

theorem step_inv (s : State) (op : Op) (h : NonNegative s) (hh : HoldsNonneg s) :
    NonNegative (step s op) ∧ HoldsNonneg (step s op) := by
  cases op with
  | openAccount a l p =>
    simp only [step, openAccount]
    split
    · exact ⟨h, hh⟩
    · exact ⟨fun b hb => h b hb, hh⟩
  | fund a amt =>
    simp only [step, fund]
    split
    · exact ⟨h, hh⟩
    · rename_i ha
      refine ⟨?_, hh⟩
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
  | auth r => exact authorize_inv s r h hh
  | rev r => exact reverse_inv s r h hh
  | adv r => exact advise_inv s r h hh
  | credit r => exact credit_inv s r h hh
  | capture k => exact capture_inv s k h hh

/-- **Teorema 5b.** Despues de cualquier secuencia, el disponible de un cliente nunca baja de menos su exposicion
    STIP; en particular, sin advices de STIP nunca es negativo. -/
theorem available_never_negative (ops : List Op) : NonNegative (run State.init ops) := by
  suffices ∀ s, NonNegative s → HoldsNonneg s → NonNegative (run s ops) from
    this State.init (by intro a _; simp [available, State.init, balanceOf, forcedFor])
      (by intro x hx; simp [State.init] at hx)
  induction ops with
  | nil => intro s h _; exact h
  | cons op rest ih =>
    intro s h hh
    have hs := step_inv s op h hh
    exact ih (step s op) hs.1 hs.2

/-! ## Teorema 3: reversos -/

/-- **Teorema 3 (reverso antes que la original).** Si el 0420 llega antes que su 0200, el reverso no toca el ledger ni
    los holds, y cuando la original llega se rechaza con 12 sin cambiar nada. -/
theorem reversal_before_original (s : State) (r : Request)
    (hm : r.macValid = true) (hk : r.key.kind = 0)
    (hnone : lookupProcessed r.key s.processed = none)
    (hrnone : lookupProcessed r.key.reversal s.processed = none) :
    (reverse s r).1.journals = s.journals ∧ (reverse s r).1.holds = s.holds ∧
      authorize (reverse s r).1 r = ((reverse s r).1, .reversed) := by
  simp [reverse, authorize, hm, hnone, hrnone, lookupProcessed, tombstone, revAck]

/-- **Teorema 3b (reverso total o parcial).** Reversar una original aprobada dejando dispensado `keep`
    (0 = reverso total) deja a cada cuenta de cliente como antes de la original, menos lo efectivamente dispensado.
    (Lo dispensado queda retenido en la transitoria de holds hasta el clearing: por eso el enunciado es para clientes.) -/
theorem reversal_restores_balances (s : State) (r : Request)
    (hm : r.macValid = true) (hk : r.key.kind = 0)
    (hnone : lookupProcessed r.key s.processed = none)
    (hrnone : lookupProcessed r.key.reversal s.processed = none)
    (happ : (authorize s r).2 = .approved) (hkeep0 : 0 ≤ r.keep) :
    ∀ acc : Account, findAccount r.account s.accounts = some acc → r.keep < r.amount →
      ∀ a, isSystem a = false → available (reverse (authorize s r).1 r).1 a =
        available s a - (if acc.id = a then r.keep else 0) := by
  have hne : r.key.reversal ≠ r.key := (Key.ne_reversal r.key hk).symm
  have hne2 : r.key ≠ r.key.reversal := Key.ne_reversal r.key hk
  intro acc0 hacc0 hlt a ha
  have hta : holdTransit ≠ a := holdTransit_ne a ha
  rcases decide_cases s r with ⟨hno, _⟩ | ⟨acc, accs, hd, hsys, hpos, _, hfind⟩
  · simp [authorize, hm, hnone] at happ
    exact absurd happ hno
  · -- `decide` aprobo con la misma cuenta que `findAccount`
    have hsame : acc = acc0 := by rw [hacc0] at hfind; exact (Option.some.inj hfind).symm
    subst hsame
    have hA : authorize s r =
        ({ s with accounts := accs, journals := post s.journals (holdJournal acc.id r.amount),
                  holds := ⟨r.key, acc.id, r.amount, false⟩ :: s.holds,
                  processed := ⟨r.key, r.fingerprint, .approved⟩ :: s.processed }, .approved) := by
      simp [authorize, hm, hnone, hd]
    rw [hA]
    have hc : (r.fingerprint = r.fingerprint ∧ 0 ≤ r.keep ∧ r.keep < r.amount) := ⟨rfl, hkeep0, hlt⟩
    simp [reverse, hm, lookupProcessed, hne, hne2, hrnone, findHold, hkeep0, hlt, available, post_hold,
      post_release, balanceOf_append, balanceOf]
    have hcancel := hold_release_cancel acc.id a r.amount
    simp only [holdJournal, releaseJournal, entriesBalanceOf] at hcancel ⊢
    by_cases h1 : acc.id = a <;> simp_all <;> omega

/-! ## Advices de STIP -/

/-- **Teorema STIP.** Si el advice llega antes que la original (el emisor nunca la vio), crea un unico hold forzado, y
    cuando la original llega tarde se devuelve la aprobacion de STIP sin un segundo debito. -/
theorem advice_then_late_original_no_double_debit (s : State) (r : Request) (acc : Account)
    (hm : r.macValid = true) (hk : r.key.kind = 0)
    (hacc : findAccount r.account s.accounts = some acc) (hsys : isSystem acc.id = false) (hpos : 0 < r.amount)
    (hnone : lookupProcessed r.key s.processed = none)
    (hanone : lookupProcessed r.key.advice s.processed = none) :
    (advise s r).1.holds = ⟨r.key, acc.id, r.amount, true⟩ :: s.holds ∧
      authorize (advise s r).1 r = ((advise s r).1, .approved) := by
  have hc : ¬ (isSystem acc.id = true ∨ r.amount ≤ 0) := by
    intro hh; rcases hh with h1 | h2
    · simp [hsys] at h1
    · omega
  simp [advise, authorize, hm, hacc, hc, hnone, hanone, forcedHold, lookupProcessed, standIn, advAck]

/-! ## Credito de depositos QR (M3) -/

/-- **Teorema 2''.** Procesar dos veces el mismo credito (0220) no cambia el estado y devuelve la misma respuesta: un
    deposito verificado se acredita una sola vez aunque qr-service reintente. -/
theorem credit_idempotent (s : State) (r : Request) :
    credit (credit s r).1 r = credit s r := by
  cases hl : lookupProcessed r.key s.processed with
  | some p => simp [credit, hl]
  | none => simp [credit, hl, lookupProcessed]

/-- Misma clave con distinta huella: 94 y ningun efecto (ni ledger ni registro). -/
theorem credit_collision_no_effect (s : State) (r : Request) (p : Processed)
    (hl : lookupProcessed r.key s.processed = some p) (hf : p.fingerprint ≠ r.fingerprint) :
    credit s r = (s, .duplicateCollision) := by
  simp [credit, hl, hf]

/-! ## Clearing (M5) -/

/-- **Teorema 8a.** Capturar dos veces no mueve plata dos veces: la segunda captura devuelve lo mismo sin efecto. -/
theorem capture_idempotent (s : State) (k : Key) : capture (capture s k).1 k = capture s k := by
  cases hl : lookupProcessed k.capture s.processed with
  | some p => simp [capture, hl]
  | none =>
    cases hf : findHold k s.holds with
    | none => simp [capture, hl, hf]
    | some h =>
      by_cases hc : h.amount ≤ 0 ∨ (h.forced = true ∧ available s h.account + forcedFor h.account s.holds - h.amount < 0)
      · simp [capture, hl, hf, hc]
      · simp [capture, hl, hf, hc, lookupProcessed]

/-- **Teorema 8b.** La captura nunca cambia el saldo disponible de un cliente (el debito ocurrio al retener). -/
theorem capture_never_changes_clients (s : State) (k : Key) (b : AccountId) (hb : isSystem b = false) :
    available (capture s k).1 b = available s b :=
  capture_available s k b hb

/-- **Teorema 8c.** Un reverso sin hold activo de su original no mueve plata (solo registra el acuse). Como la captura
    saca el hold de la lista, un reverso que llega despues del clearing no devuelve dinero: se resuelve por contracargo,
    fuera del switch. -/
theorem reverse_without_hold_no_money (s : State) (r : Request) (h : findHold r.key s.holds = none) :
    (reverse s r).1.journals = s.journals := by
  unfold reverse
  split
  · rfl
  · split
    · rfl
    · split
      · rfl
      · simp [h]

/-- La captura aprobada saca el hold capturado: despues de capturar, el reverso de esa original no lo encuentra
    (con un solo hold por clave, que es lo que garantizan las idempotencias del 0200 y del 0120). -/
theorem capture_removes_hold (s : State) (k : Key) (h : Hold) (hf : findHold k s.holds = some h)
    (hnone : lookupProcessed k.capture s.processed = none)
    (hok : ¬ (h.amount ≤ 0 ∨ (h.forced = true ∧ available s h.account + forcedFor h.account s.holds - h.amount < 0))) :
    (capture s k).1.holds = removeHold k s.holds := by
  simp [capture, hnone, hf, hok]

end Switch
