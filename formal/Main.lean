import Switch

/-
  Modelo ejecutable para tests basados en modelo (jqwik ↔ Lean).

  Protocolo por stdin, un comando por linea:
    OPEN <cuenta> <limite_diario>
    FUND <cuenta> <importe>
    AUTH <terminal> <stan> <huella> <cuenta> <importe> <mac 0|1>
    REV  <terminal> <stan> <huella> <cuenta> <importe> <mac 0|1>   (reverso 0420 de la original terminal/stan)
  Salida: una linea por comando ("OK" o el codigo de respuesta ISO) y al final, por cada cuenta
  abierta, "BAL <cuenta> <disponible> <holds>", seguido de "SUM <suma del ledger>".
-/
open Switch

def parseInt? (s : String) : Option Int :=
  if s.startsWith "-" then (s.drop 1).toNat?.map (fun n => -(n : Int)) else s.toNat?.map (fun n => (n : Int))

def exec (s : State) (line : String) : Option (State × String) :=
  match (line.splitOn " ").filter (· ≠ "") with
  | ["OPEN", a, l] => do
      let a ← a.toNat?; let l ← parseInt? l
      pure (openAccount s a l, "OK")
  | ["FUND", a, amt] => do
      let a ← a.toNat?; let amt ← amt.toNat?
      pure (fund s a amt, "OK")
  | ["AUTH", t, stan, fp, a, amt, mac] => do
      let t ← t.toNat?; let stan ← stan.toNat?; let fp ← fp.toNat?
      let a ← a.toNat?; let amt ← parseInt? amt
      let r : Request := ⟨⟨t, stan, false⟩, fp, a, amt, mac == "1"⟩
      let (s', resp) := authorize s r
      pure (s', resp.code)
  | ["REV", t, stan, fp, a, amt, mac] => do
      let t ← t.toNat?; let stan ← stan.toNat?; let fp ← fp.toNat?
      let a ← a.toNat?; let amt ← parseInt? amt
      -- La clave es la de la original: el reverso repite terminal y STAN del 0200 (spec M2).
      let r : Request := ⟨⟨t, stan, false⟩, fp, a, amt, mac == "1"⟩
      let (s', resp) := reverse s r
      pure (s', resp.code)
  | [] => none
  | _ => none

partial def loop (stdin : IO.FS.Stream) (stdout : IO.FS.Stream) (s : State) : IO State := do
  let line ← stdin.getLine
  if line.isEmpty then return s
  let line := line.trimAsciiEnd.toString
  match exec s line with
  | some (s', out) => stdout.putStrLn out; stdout.flush; loop stdin stdout s'
  | none =>
    if line.isEmpty then loop stdin stdout s
    else do stdout.putStrLn s!"ERR {line}"; stdout.flush; loop stdin stdout s

def main : IO Unit := do
  let stdin ← IO.getStdin
  let stdout ← IO.getStdout
  let s ← loop stdin stdout State.init
  for acc in s.accounts do
    stdout.putStrLn s!"BAL {acc.id} {available s acc.id} {heldFor acc.id s.holds}"
  stdout.putStrLn s!"SUM {ledgerSum s.journals}"
