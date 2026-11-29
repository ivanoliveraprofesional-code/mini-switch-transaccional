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

/-!
  ADR 0033: cadena particionada. Cada cadena v2 arranca en la cabeza de la cadena v1 (congelada), asi que la historia
  completa de una cadena es `parte_v2 ++ v1` (del mas nuevo al mas viejo) y su cabeza es `chainHead` de esa lista. Se
  anclan las cabezas de todas las cadenas.
-/

/-- Cabezas de las cadenas, dadas sus historias completas. -/
def heads (histories : List (List Journal)) : List Digest := histories.map (chainHead H genesis)

/-- **Teorema 6, particionado.** Si las cabezas de todas las cadenas coinciden, la historia completa de cada una (su
    parte v2 y la v1 sobre la que arranca) es identica. -/
theorem sharded_anchored_equal
    (hinj : ∀ d₁ d₂ j₁ j₂, H d₁ j₁ = H d₂ j₂ → d₁ = d₂ ∧ j₁ = j₂)
    (hgen : ∀ d j, H d j ≠ genesis) :
    ∀ (hs hs' : List (List Journal)), heads H genesis hs = heads H genesis hs' → hs = hs' := by
  intro hs
  induction hs with
  | nil =>
    intro hs' h
    cases hs' with
    | nil => rfl
    | cons _ _ => simp [heads] at h
  | cons x xs ih =>
    intro hs' h
    cases hs' with
    | nil => simp [heads] at h
    | cons y ys =>
      simp only [heads, List.map_cons, List.cons.injEq] at h
      have hx : x = y := anchored_chains_equal H genesis hinj hgen x y _ rfl h.1.symm
      have hrest : xs = ys := ih ys h.2
      rw [hx, hrest]

/-- Corolario: tocar cualquier journal de cualquier cadena (o de la v1, que esta en todas) cambia alguna cabeza. -/
theorem sharded_tamper_detected
    (hinj : ∀ d₁ d₂ j₁ j₂, H d₁ j₁ = H d₂ j₂ → d₁ = d₂ ∧ j₁ = j₂)
    (hgen : ∀ d j, H d j ≠ genesis)
    (hs hs' : List (List Journal)) (hne : hs ≠ hs') :
    heads H genesis hs ≠ heads H genesis hs' := fun h => hne (sharded_anchored_equal H genesis hinj hgen hs hs' h)

/-- Arbol de Merkle: hojas = cabezas de las cadenas, nodo = hash de los dos hijos. -/
inductive Merkle (Digest : Type) where
  | leaf : Digest → Merkle Digest
  | node : Merkle Digest → Merkle Digest → Merkle Digest

/-- Raiz del arbol con la funcion de nodo `N`. -/
def Merkle.root (N : Digest → Digest → Digest) : Merkle Digest → Digest
  | .leaf d => d
  | .node l r => N (root N l) (root N r)

/-- Hojas en orden. -/
def Merkle.leaves : Merkle Digest → List Digest
  | .leaf d => [d]
  | .node l r => leaves l ++ leaves r

/-- Dos arboles con la misma forma (el de 16 hojas siempre tiene la misma). -/
inductive Merkle.SameShape : Merkle Digest → Merkle Digest → Prop where
  | leaf (a b : Digest) : SameShape (.leaf a) (.leaf b)
  | node {l r l' r' : Merkle Digest} : SameShape l l' → SameShape r r' → SameShape (.node l r) (.node l' r')

/-- **Raiz Merkle inyectiva** (con `N` resistente a colisiones): misma forma y misma raiz ⇒ mismas cabezas. -/
theorem merkle_root_injective (N : Digest → Digest → Digest)
    (hN : ∀ a b c d, N a b = N c d → a = c ∧ b = d) :
    ∀ (t t' : Merkle Digest), Merkle.SameShape t t' → Merkle.root N t = Merkle.root N t' →
      Merkle.leaves t = Merkle.leaves t' := by
  intro t t' hs
  induction hs with
  | leaf a b =>
    intro h
    simp only [Merkle.root] at h
    simp [Merkle.leaves, h]
  | node _ _ ihl ihr =>
    intro h
    simp only [Merkle.root] at h
    have ⟨hl, hr⟩ := hN _ _ _ _ h
    simp only [Merkle.leaves, ihl hl, ihr hr]

end Switch
