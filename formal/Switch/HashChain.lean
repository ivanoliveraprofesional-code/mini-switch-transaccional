import Switch.Ledger

/-
  Teorema 6: ledger encadenado por hash (ADR 0004).

  `entry_hash = H(prev_hash, journal)`. Lean no puede probar nada de SHA-256 en si; se modela
  la resistencia a colisiones como inyectividad de `H` (modelo ideal) y se supone que ningun
  hash coincide con el valor genesis. Con eso: si dos ledgers verifican contra la misma cabeza
  anclada, son identicos journal por journal (cualquier modificacion retroactiva se detecta).
-/
namespace Switch

variable {Digest : Type} (H : Digest → Journal → Digest) (genesis : Digest)

/-- Hash de cabeza. El ledger se representa del mas nuevo al mas viejo. -/
def chainHead : List Journal → Digest
  | [] => genesis
  | j :: older => H (chainHead older) j

def verifies (l : List Journal) (anchor : Digest) : Prop := chainHead H genesis l = anchor

/-- **Teorema 6.** Dos ledgers que verifican contra la misma ancla son identicos. -/
theorem anchored_chains_equal
    (hinj : ∀ d₁ d₂ j₁ j₂, H d₁ j₁ = H d₂ j₂ → d₁ = d₂ ∧ j₁ = j₂)
    (hgen : ∀ d j, H d j ≠ genesis) :
    ∀ (l₁ l₂ : List Journal) (anchor : Digest),
      verifies H genesis l₁ anchor → verifies H genesis l₂ anchor → l₁ = l₂ := by
  intro l₁
  induction l₁ with
  | nil =>
    intro l₂ anchor h₁ h₂
    cases l₂ with
    | nil => rfl
    | cons j rest =>
      simp only [verifies, chainHead] at h₁ h₂
      exact absurd (h₂.trans h₁.symm) (hgen _ _)
  | cons j₁ rest₁ ih =>
    intro l₂ anchor h₁ h₂
    cases l₂ with
    | nil =>
      simp only [verifies, chainHead] at h₁ h₂
      exact absurd (h₁.trans h₂.symm) (hgen _ _)
    | cons j₂ rest₂ =>
      simp only [verifies, chainHead] at h₁ h₂
      have ⟨hprev, hj⟩ := hinj _ _ _ _ (h₁.trans h₂.symm)
      subst hj
      have := ih rest₂ (chainHead H genesis rest₁) rfl hprev.symm
      subst this
      rfl

/-- Corolario: modificar cualquier journal historico cambia la cabeza (se detecta contra el ancla). -/
theorem tamper_detected
    (hinj : ∀ d₁ d₂ j₁ j₂, H d₁ j₁ = H d₂ j₂ → d₁ = d₂ ∧ j₁ = j₂)
    (hgen : ∀ d j, H d j ≠ genesis)
    (l l' : List Journal) (hne : l ≠ l') :
    chainHead H genesis l ≠ chainHead H genesis l' := by
  intro heq
  exact hne (anchored_chains_equal H genesis hinj hgen l l' _ rfl heq.symm)

end Switch
