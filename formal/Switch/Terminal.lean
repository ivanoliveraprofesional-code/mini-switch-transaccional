import Switch.Authorizer

/-
  Estado de una terminal frente a un compromiso (spec docs/specs/terminal-comprometida.md, ADR 0030).

  Correspondencia con Java (`dev.miniswitch.common.terminal.TerminalStatus`): mismos estados, eventos y transiciones.
  Un evento no permitido se rechaza y NO cambia el estado.

    ACTIVE ──quarantine──▶ QUARANTINED ──release──▶ ACTIVE        (cuarentena: automatica y reversible)
    ACTIVE | QUARANTINED ──revoke──▶ REVOKED                       (revocacion: humana, irreversible)

  El gateway solo deja pasar al emisor los mensajes de una terminal ACTIVE (`gatewayStep`). Los reversos que el propio
  gateway origina desde su SAF (ADR 0007) no son mensajes de la terminal y no estan en este modelo: devuelven dinero.
-/
namespace Switch.Terminal

inductive St where
  | active | quarantined | revoked
  deriving DecidableEq, Repr

inductive Ev where
  | quarantine  -- el detector o operaciones
  | release     -- solo operaciones
  | revoke      -- un humano con la clave de la CA (CRL)
  deriving DecidableEq, Repr

def step : St → Ev → Option St
  | .active, .quarantine => some .quarantined
  | .quarantined, .quarantine => some .quarantined
  | .quarantined, .release => some .active
  | .active, .revoke => some .revoked
  | .quarantined, .revoke => some .revoked
  | _, _ => none

def runSt : St → List Ev → St
  | s, [] => s
  | s, e :: es => runSt ((step s e).getD s) es

/-- Que eventos se aceptaron (para el test basado en modelo contra Java). -/
def accepted : St → List Ev → List Bool
  | _, [] => []
  | s, e :: es => (step s e).isSome :: accepted ((step s e).getD s) es

/-- El gateway solo admite mensajes de una terminal ACTIVE. -/
def admits : St → Bool
  | .active => true
  | _ => false

/-- Una operacion de dinero que llega desde la terminal, filtrada por el gateway segun su estado. -/
def gatewayStep (t : St) (s : Switch.State) (op : Switch.Op) : Switch.State :=
  if admits t then Switch.step s op else s

/-- El sistema combinado: eventos de estado de la terminal intercalados con sus operaciones de dinero. -/
inductive Cmd where
  | term (e : Ev)
  | op (o : Switch.Op)

def sys : St × Switch.State → Cmd → St × Switch.State
  | (t, s), .term e => ((step t e).getD t, s)
  | (t, s), .op o => (t, gatewayStep t s o)

def runSys (x : St × Switch.State) (l : List Cmd) : St × Switch.State := l.foldl sys x

/-! ## Lemas -/

theorem revoked_absorbing (e : Ev) : step .revoked e = none := by
  cases e <;> rfl

theorem release_only_from_quarantined (s : St) (h : s ≠ .quarantined) : step s .release = none := by
  cases s <;> simp_all [step]

theorem never_leaves_revoked (l : List Ev) : runSt .revoked l = .revoked := by
  induction l with
  | nil => rfl
  | cons e es ih => simp only [runSt, revoked_absorbing, Option.getD_none]; exact ih

theorem not_active_no_effect (t : St) (s : Switch.State) (op : Switch.Op) (h : t ≠ .active) :
    gatewayStep t s op = s := by
  cases t <;> simp_all [gatewayStep, admits]

/-- Desde QUARANTINED, cualquier evento que no sea `release` deja a la terminal sin admitir (QUARANTINED o REVOKED). -/
theorem quarantined_stays_blocked (e : Ev) (h : e ≠ .release) : (step .quarantined e).getD .quarantined ≠ .active := by
  cases e <;> simp_all [step]

/-! ## Teorema 9: terminal comprometida -/

/-- **Teorema 9a.** REVOKED es absorbente: ninguna secuencia de eventos (tampoco un `release`) saca a una terminal de
    REVOKED. Volver a operar exige un certificado nuevo, que es otra terminal para el CRL. -/
theorem revoked_is_final (l : List Ev) : runSt .revoked l = .revoked := never_leaves_revoked l

/-- **Teorema 9b.** Una terminal revocada no mueve dinero nunca mas: para cualquier secuencia intercalada de eventos de
    estado y operaciones (autorizaciones, reversos, advices, creditos, capturas) que lleguen desde ella, el estado del
    emisor (ledger, holds, idempotencia) queda exactamente igual. -/
theorem revoked_no_money_forever (s : Switch.State) (l : List Cmd) :
    runSys (.revoked, s) l = (.revoked, s) := by
  induction l with
  | nil => rfl
  | cons c cs ih =>
    unfold runSys at *
    simp only [List.foldl_cons]
    cases c with
    | term e => simp only [sys, revoked_absorbing, Option.getD_none]; exact ih
    | op o => simp only [sys, not_active_no_effect .revoked s o (by decide)]; exact ih

/-- **Teorema 9c.** Una terminal en cuarentena no mueve dinero hasta que operaciones la libera: si la secuencia no
    tiene `release`, el estado del emisor queda igual (pase lo que pase, incluida una revocacion en el medio). -/
theorem quarantined_no_money_until_release (s : Switch.State) (l : List Cmd)
    (h : ∀ c ∈ l, match c with | .term .release => False | _ => True) :
    ∀ t, t ≠ .active → (runSys (t, s) l).2 = s := by
  induction l with
  | nil => intro t _; rfl
  | cons c cs ih =>
    intro t ht
    unfold runSys at *
    simp only [List.foldl_cons]
    have hcs : ∀ c ∈ cs, match c with | .term .release => False | _ => True :=
      fun c hc => h c (List.mem_cons_of_mem _ hc)
    cases c with
    | term e =>
      have he : e ≠ .release := by
        intro he; subst he; exact h (.term .release) List.mem_cons_self
      simp only [sys]
      apply ih hcs
      cases t with
      | active => exact absurd rfl ht
      | quarantined => exact quarantined_stays_blocked e he
      | revoked => simp [revoked_absorbing]
    | op o =>
      simp only [sys, not_active_no_effect t s o ht]
      exact ih hcs t ht

/-- **Teorema 9d.** Solo `release` vuelve a ACTIVE, y solo desde QUARANTINED. -/
theorem only_release_reactivates (s : St) (e : Ev) (h : step s e = some .active) :
    s = .quarantined ∧ e = .release := by
  cases s <;> cases e <;> simp_all [step]

end Switch.Terminal
