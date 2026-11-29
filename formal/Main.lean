import Switch

/-
  Modelo ejecutable para tests basados en modelo (jqwik ↔ Lean).

  Protocolo por stdin, un comando por linea:
    OPEN <cuenta> <limite_diario> <pin 0|1>
    FUND <cuenta> <importe>
    AUTH <terminal> <stan> <huella> <cuenta> <importe> <mac 0|1> <pinOk 0|1>
    REV  <terminal> <stan> <huella> <cuenta> <importe> <mac 0|1> <dispensado>   (0420 de la original terminal/stan)
    ADV  <terminal> <stan> <huella> <cuenta> <importe>                         (0120 de STIP de esa original)
    CRED <terminal> <stan> <huella> <cuenta> <importe>                         (0220: credito de un deposito QR)
    CAP  <terminal> <stan>                                                     (clearing: captura del hold de esa original)
    QR   <w|d> <evento> ...   maquina de estados QR desde CREATED -> "QRS <estado> <aceptados 0/1> <escaneos>"
    TERM <evento> ...         estado de una terminal desde ACTIVE -> "TRS <estado> <aceptados 0/1>"
  Salida: una linea por comando ("OK" o el codigo de respuesta ISO) y al final, por cada cuenta
  abierta, "BAL <cuenta> <disponible> <holds> <intentos PIN>", seguido de "SUM <suma del ledger>".
-/
open Switch

def parseInt? (s : String) : Option Int :=
  if s.startsWith "-" then (s.drop 1).toNat?.map (fun n => -(n : Int)) else s.toNat?.map (fun n => (n : Int))

/-- La clave es la de la original (kind 0): el 0420 y el 0120 repiten terminal y STAN del 0200 (spec M2). -/
def request (t stan fp a : Nat) (amt : Int) (mac pinOk : Bool) (keep : Int) : Request :=
  ⟨⟨t, stan, 0⟩, fp, a, amt, mac, pinOk, keep⟩

def parseQrEv : String → Option Qr.Ev
  | "scan" => some .scan | "approve" => some .approve | "decline" => some .decline | "unknown" => some .unknown
  | "dispensed" => some .dispensed | "notDispensed" => some .notDispensed | "partialDispensed" => some .partialDispensed
  | "count" => some .count
  | "verify" => some .verify | "reject" => some .reject | "expire" => some .expire
  | _ => none

def qrStName : Qr.St → String
  | .created => "CREATED" | .scanned => "SCANNED" | .authorized => "AUTHORIZED" | .dispensed => "DISPENSED"
  | .declined => "DECLINED" | .expired => "EXPIRED" | .reversed => "REVERSED"
  | .pending => "PENDING_VERIFICATION" | .credited => "CREDITED" | .rejected => "REJECTED"

def parseTermEv : String → Option Terminal.Ev
  | "quarantine" => some .quarantine | "release" => some .release | "revoke" => some .revoke
  | _ => none

def termStName : Terminal.St → String
  | .active => "ACTIVE" | .quarantined => "QUARANTINED" | .revoked => "REVOKED"

def bitString (l : List Bool) : String :=
  let b := String.ofList (l.map (fun b => if b then '1' else '0'))
  if b.isEmpty then "-" else b

def exec (s : State) (line : String) : Option (State × String) :=
  match (line.splitOn " ").filter (· ≠ "") with
  | ["OPEN", a, l, pin] => do
      let a ← a.toNat?; let l ← parseInt? l
      pure (openAccount s a l (pin == "1"), "OK")
  | ["FUND", a, amt] => do
      let a ← a.toNat?; let amt ← amt.toNat?
      pure (fund s a amt, "OK")
  | ["AUTH", t, stan, fp, a, amt, mac, pinOk] => do
      let t ← t.toNat?; let stan ← stan.toNat?; let fp ← fp.toNat?
      let a ← a.toNat?; let amt ← parseInt? amt
      let (s', resp) := authorize s (request t stan fp a amt (mac == "1") (pinOk == "1") 0)
      pure (s', resp.code)
  | ["REV", t, stan, fp, a, amt, mac, keep] => do
      let t ← t.toNat?; let stan ← stan.toNat?; let fp ← fp.toNat?
      let a ← a.toNat?; let amt ← parseInt? amt; let keep ← parseInt? keep
      let (s', resp) := reverse s (request t stan fp a amt (mac == "1") true keep)
      pure (s', resp.code)
  | ["ADV", t, stan, fp, a, amt] => do
      let t ← t.toNat?; let stan ← stan.toNat?; let fp ← fp.toNat?
      let a ← a.toNat?; let amt ← parseInt? amt
      let (s', resp) := advise s (request t stan fp a amt true true 0)
      pure (s', resp.code)
  | ["CRED", t, stan, fp, a, amt] => do
      let t ← t.toNat?; let stan ← stan.toNat?; let fp ← fp.toNat?
      let a ← a.toNat?; let amt ← parseInt? amt
      let (s', resp) := credit s ⟨⟨t, stan, 3⟩, fp, a, amt, true, true, 0⟩
      pure (s', resp.code)
  | ["CAP", t, stan] => do
      let t ← t.toNat?; let stan ← stan.toNat?
      let (s', resp) := capture s ⟨t, stan, 0⟩
      pure (s', resp.code)
  | "QR" :: kind :: evs => do
      let k ← match kind with | "w" => some Qr.Kind.withdrawal | "d" => some Qr.Kind.deposit | _ => none
      let evs ← evs.mapM parseQrEv
      let bits := String.ofList ((Qr.accepted k .created evs).map (fun b => if b then '1' else '0'))
      pure (s, s!"QRS {qrStName (Qr.runSt k .created evs)} {if bits.isEmpty then "-" else bits} {Qr.acceptedScans k .created evs}")
  | "TERM" :: evs => do
      let evs ← evs.mapM parseTermEv
      pure (s, s!"TRS {termStName (Terminal.runSt .active evs)} {bitString (Terminal.accepted .active evs)}")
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
    stdout.putStrLn s!"BAL {acc.id} {available s acc.id} {heldFor acc.id s.holds} {acc.pinTries}"
  stdout.putStrLn s!"SUM {ledgerSum s.journals}"
