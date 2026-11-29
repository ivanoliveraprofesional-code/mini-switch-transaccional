/-
  Modelo de la maquina de estados de sesiones QR (M3, spec docs/specs/M3-qr.md).

  Correspondencia con Java (`dev.miniswitch.qr.domain.QrStateMachine`): mismos estados, eventos y transiciones.
  Un evento no permitido en un estado se rechaza y NO cambia el estado (en Java: la transicion no se aplica y la
  operacion responde un error; en la base, el compare-and-set `UPDATE ... WHERE state = :desde` no afecta filas).

  Extraccion: CREATED → SCANNED → AUTHORIZED → DISPENSED (todo o en parte) | REVERSED,  SCANNED → DECLINED | REVERSED,
              CREATED/SCANNED → EXPIRED.
  Deposito:   CREATED → SCANNED → PENDING_VERIFICATION → CREDITED | REJECTED,  CREATED/SCANNED → EXPIRED.

  Decision de diseno (ADR 0026): sin confirmacion de la terminal NO se libera el hold de una extraccion autorizada ni
  se acredita un deposito: `expire` no mueve AUTHORIZED ni PENDING_VERIFICATION. Esas sesiones las cierra la terminal o
  la conciliacion (M5) con `dispensed`/`notDispensed` o `verify`/`reject`.
-/
namespace Switch.Qr

inductive Kind where
  | withdrawal
  | deposit
  deriving DecidableEq, Repr

inductive St where
  | created | scanned | authorized | dispensed | declined | expired | reversed
  | pending | credited | rejected
  deriving DecidableEq, Repr

inductive Ev where
  | scan          -- la terminal presenta el token (consumo: compare-and-set CREATED → SCANNED)
  | approve       -- el emisor aprobo la extraccion (hold)
  | decline       -- el emisor la rechazo
  | unknown       -- sin respuesta del emisor: se compensa con un reverso
  | dispensed     -- la terminal (o la conciliacion) confirma el dispensado
  | notDispensed  -- la terminal (o la conciliacion) informa que no dispenso: reverso
  | partialDispensed -- dispenso menos de lo autorizado: cierra como dispensada y se reversa la diferencia (campo 95)
  | count         -- la terminal informa el conteo de billetes del deposito
  | verify        -- el conteo se verifico: se acredita
  | reject        -- el conteo no se verifico: no se acredita
  | expire        -- barrido por TTL
  deriving DecidableEq, Repr

def St.isFinal : St → Bool
  | .dispensed | .declined | .expired | .reversed | .credited | .rejected => true
  | _ => false

def step : Kind → St → Ev → Option St
  | _, .created, .scan => some .scanned
  | _, .created, .expire => some .expired
  | _, .scanned, .expire => some .expired
  | .withdrawal, .scanned, .approve => some .authorized
  | .withdrawal, .scanned, .decline => some .declined
  | .withdrawal, .scanned, .unknown => some .reversed
  | .withdrawal, .authorized, .dispensed => some .dispensed
  | .withdrawal, .authorized, .notDispensed => some .reversed
  | .withdrawal, .authorized, .partialDispensed => some .dispensed
  | .deposit, .scanned, .count => some .pending
  | .deposit, .pending, .verify => some .credited
  | .deposit, .pending, .reject => some .rejected
  | _, _, _ => none

/-- Estado despues de una secuencia de eventos (los rechazados no cambian nada). -/
def runSt (k : Kind) : St → List Ev → St
  | s, [] => s
  | s, e :: es => runSt k ((step k s e).getD s) es

/-- Cuantas veces se acepto un `scan` (= cuantas veces se consumio el token). -/
def acceptedScans (k : Kind) : St → List Ev → Nat
  | _, [] => 0
  | s, e :: es => (if e = .scan ∧ (step k s e).isSome then 1 else 0) + acceptedScans k ((step k s e).getD s) es

/-- Que eventos se aceptaron (para el test basado en modelo contra Java). -/
def accepted (k : Kind) : St → List Ev → List Bool
  | _, [] => []
  | s, e :: es => (step k s e).isSome :: accepted k ((step k s e).getD s) es

/-! ## Lemas -/

theorem final_absorbing (k : Kind) (s : St) (e : Ev) (h : s.isFinal = true) : step k s e = none := by
  cases k <;> cases s <;> cases e <;> simp_all [step, St.isFinal]

theorem never_back_to_created (k : Kind) (s : St) (e : Ev) : step k s e ≠ some .created := by
  cases k <;> cases s <;> cases e <;> simp [step]

theorem scan_only_from_created (k : Kind) (s : St) (h : s ≠ .created) : step k s .scan = none := by
  cases k <;> cases s <;> simp_all [step]

theorem runSt_append (k : Kind) (l1 l2 : List Ev) :
    ∀ s, runSt k s (l1 ++ l2) = runSt k (runSt k s l1) l2 := by
  induction l1 with
  | nil => intro s; rfl
  | cons e es ih => intro s; simp only [List.cons_append, runSt]; exact ih _

theorem final_stable (k : Kind) (l : List Ev) : ∀ s, s.isFinal = true → runSt k s l = s := by
  induction l with
  | nil => intro s _; rfl
  | cons e es ih =>
    intro s h
    simp only [runSt, final_absorbing k s e h, Option.getD_none]
    exact ih s h

theorem no_scan_after_consumed (k : Kind) (l : List Ev) : ∀ s, s ≠ .created → acceptedScans k s l = 0 := by
  induction l with
  | nil => intro s _; rfl
  | cons e es ih =>
    intro s hs
    simp only [acceptedScans]
    have hnext : (step k s e).getD s ≠ .created := by
      cases hst : step k s e with
      | none => simpa using hs
      | some t =>
        simp only [Option.getD_some]
        intro ht; subst ht; exact never_back_to_created k s e hst
    rw [ih _ hnext]
    by_cases he : e = .scan
    · subst he; simp [scan_only_from_created k s hs]
    · simp [he]

/-- El dispensado parcial solo cierra una extraccion autorizada: no existe antes de la aprobacion del emisor (no hay
    hold que reversar en parte), ni en un deposito, ni despues de cerrar (no se reversa dos veces). El importe y el
    reverso con campo 95 son `Switch.reverse` (teorema 3b). -/
theorem partial_only_from_authorized (k : Kind) (s t : St) (h : step k s .partialDispensed = some t) :
    k = .withdrawal ∧ s = .authorized ∧ t = .dispensed := by
  cases k <;> cases s <;> simp_all [step]

/-! ## Teorema 4: maquina de estados QR -/

/-- **Teorema 4a.** El token de una sesion se consume como maximo una vez, para cualquier secuencia de eventos (incluidos
    escaneos repetidos, concurrentes o fuera de orden). -/
theorem token_consumed_at_most_once (k : Kind) (l : List Ev) : ∀ s, acceptedScans k s l ≤ 1 := by
  induction l with
  | nil => intro s; simp [acceptedScans]
  | cons e es ih =>
    intro s
    by_cases hs : s = .created
    · subst hs
      simp only [acceptedScans]
      cases hst : step k .created e with
      | none =>
        simp only [Option.isSome_none, Option.getD_none]
        have := ih .created
        simp; omega
      | some t =>
        simp only [Option.getD_some, Option.isSome_some]
        have ht : t ≠ .created := fun ht => never_back_to_created k .created e (ht ▸ hst)
        rw [no_scan_after_consumed k es t ht]
        split <;> omega
    · rw [no_scan_after_consumed k (e :: es) s hs]; omega

/-- **Teorema 4b.** Un estado final no cambia nunca: si una sesion llega a un estado final despues de `l1`, cualquier
    continuacion `l2` la deja en ese mismo estado. Es decir, una sesion termina en a lo sumo un estado final. -/
theorem exactly_one_final (k : Kind) (s : St) (l1 l2 : List Ev) (h : (runSt k s l1).isFinal = true) :
    runSt k s (l1 ++ l2) = runSt k s l1 := by
  rw [runSt_append]; exact final_stable k l2 _ h

/-- Estados alcanzables desde CREATED para cada tipo de sesion. -/
inductive Reachable (k : Kind) : St → Prop where
  | init : Reachable k .created
  | next {s t : St} (e : Ev) : Reachable k s → step k s e = some t → Reachable k t

def validFor : Kind → St → Bool
  | .withdrawal, s => s != .pending && s != .credited && s != .rejected
  | .deposit, s => s != .authorized && s != .dispensed && s != .declined && s != .reversed

theorem reachable_valid (k : Kind) (s : St) (h : Reachable k s) : validFor k s = true := by
  induction h with
  | init => cases k <;> rfl
  | @next s t e _ hst ih =>
    cases k <;> cases s <;> cases e <;> simp [step] at hst <;> subst hst <;> simp_all [validFor]

/-- Evento con el que la terminal o la conciliacion cierran una sesion (`true` = salio bien). -/
def close : Kind → Bool → Ev
  | .withdrawal, true => .dispensed
  | .withdrawal, false => .notDispensed
  | .deposit, true => .verify
  | .deposit, false => .reject

/-- **Teorema 4c.** Toda sesion alcanzable termina en un estado final: el barrido por TTL seguido de la decision de la
    terminal o de la conciliacion (cualquiera sea) la cierra. Junto con 4b: exactamente un estado final. -/
theorem every_session_closes (k : Kind) (s : St) (b : Bool) (h : Reachable k s) :
    (runSt k s [.expire, close k b]).isFinal = true := by
  have hv := reachable_valid k s h
  cases k <;> cases b <;> cases s <;> simp_all [runSt, step, close, St.isFinal, validFor]

end Switch.Qr
