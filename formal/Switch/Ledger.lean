/-
  Ledger de doble entrada (ADR 0003).

  Un journal es una lista de asientos (cuenta, importe con signo). El ledger es la lista de journals
  en orden de llegada. Solo entran journals balanceados (suma 0): `post` es la unica forma de agregar.
-/
namespace Switch

abbrev AccountId := Nat

structure Entry where
  account : AccountId
  amount : Int
  deriving DecidableEq, Repr

abbrev Journal := List Entry

def sumEntries : List Entry → Int
  | [] => 0
  | e :: es => e.amount + sumEntries es

def ledgerSum : List Journal → Int
  | [] => 0
  | j :: js => sumEntries j + ledgerSum js

theorem ledgerSum_append (l₁ l₂ : List Journal) :
    ledgerSum (l₁ ++ l₂) = ledgerSum l₁ + ledgerSum l₂ := by
  induction l₁ with
  | nil => simp [ledgerSum]
  | cons j js ih => simp [ledgerSum, ih]; omega

/-- Saldo de una cuenta dentro de un journal. -/
def entriesBalanceOf (a : AccountId) : List Entry → Int
  | [] => 0
  | e :: es => (if e.account = a then e.amount else 0) + entriesBalanceOf a es

/-- Saldo de una cuenta: proyeccion de los asientos (nunca se guarda un saldo mutable). -/
def balanceOf (a : AccountId) : List Journal → Int
  | [] => 0
  | j :: js => entriesBalanceOf a j + balanceOf a js

theorem balanceOf_append (a : AccountId) (l₁ l₂ : List Journal) :
    balanceOf a (l₁ ++ l₂) = balanceOf a l₁ + balanceOf a l₂ := by
  induction l₁ with
  | nil => simp [balanceOf]
  | cons j js ih => simp [balanceOf, ih]; omega

/-- Unica operacion de escritura del ledger: append-only y solo si el journal balancea. -/
def post (l : List Journal) (j : Journal) : List Journal :=
  if sumEntries j = 0 then l ++ [j] else l

theorem post_preserves_zero (l : List Journal) (j : Journal) (h : ledgerSum l = 0) :
    ledgerSum (post l j) = 0 := by
  unfold post
  split
  · rename_i hj
    rw [ledgerSum_append]
    simp [ledgerSum, hj, h]
  · exact h

/-- Append-only: `post` nunca modifica ni borra journals existentes. -/
theorem post_is_extension (l : List Journal) (j : Journal) : ∃ suffix, post l j = l ++ suffix := by
  unfold post
  split
  · exact ⟨[j], rfl⟩
  · exact ⟨[], by simp⟩

end Switch
