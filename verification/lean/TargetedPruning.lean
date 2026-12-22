import Std.Tactic

/-!
  Machine-checked value-agreement proofs for targeted-mutation-kotlin observation pruning
  (assuming pure, non-throwing expressions; side effects and exceptions are guarded at AST/runtime level):
  1. Comparison order-class mask (3-bit)
  2. Short-circuiting logical && / || drop-RHS observation mask (3-state)
  3. Condition constant observation mask (2-bit)
  4. Elvis operator `a ?: b` -> `b` nullability diff-bit pruning
-/
namespace TmtKotlin

-- 1. Comparison order-class mask (LT=0, EQ=1, GT=2)
inductive OrderClass where
  | less | equal | greater
  deriving DecidableEq

def OrderClass.bit : OrderClass → Nat
  | .less => 0
  | .equal => 1
  | .greater => 2

inductive CompOp where
  | lt | le | gt | ge | eq | ne
  deriving DecidableEq

def CompOp.eval (op : CompOp) (c : OrderClass) : Bool :=
  match op with
  | .lt => c == .less
  | .le => c != .greater
  | .gt => c == .greater
  | .ge => c != .less
  | .eq => c == .equal
  | .ne => c != .equal

def CompOp.mask : CompOp → BitVec 3
  | .lt => 1
  | .le => 3
  | .gt => 4
  | .ge => 6
  | .eq => 2
  | .ne => 5

theorem comp_outcome_bit (op : CompOp) (c : OrderClass) :
    op.mask.getLsbD c.bit = op.eval c := by
  cases op <;> cases c <;> decide

private theorem mask_agreement (seen before after : BitVec 3) :
    (seen &&& (before ^^^ after) = 0#3) ↔
      ((seen.getLsbD 0 = true → before.getLsbD 0 = after.getLsbD 0) ∧
       (seen.getLsbD 1 = true → before.getLsbD 1 = after.getLsbD 1) ∧
       (seen.getLsbD 2 = true → before.getLsbD 2 = after.getLsbD 2)) := by
  bv_decide

theorem comp_mask_sound (seen : BitVec 3) (orig mutant : CompOp) :
    (seen &&& (orig.mask ^^^ mutant.mask) = 0#3) ↔
      (∀ c : OrderClass, seen.getLsbD c.bit = true → orig.eval c = mutant.eval c) := by
  rw [mask_agreement]
  constructor
  · rintro ⟨h0, h1, h2⟩ c hc
    rw [← comp_outcome_bit orig c, ← comp_outcome_bit mutant c]
    cases c
    · exact h0 hc
    · exact h1 hc
    · exact h2 hc
  · intro h
    refine ⟨?_, ?_, ?_⟩
    · intro hc; exact (comp_outcome_bit orig .less).trans ((h .less hc).trans (comp_outcome_bit mutant .less).symm)
    · intro hc; exact (comp_outcome_bit orig .equal).trans ((h .equal hc).trans (comp_outcome_bit mutant .equal).symm)
    · intro hc; exact (comp_outcome_bit orig .greater).trans ((h .greater hc).trans (comp_outcome_bit mutant .greater).symm)

-- 2. Short-circuiting logical AND: observed outcomes are:
--    bit 0: LHS = false (RHS not evaluated)
--    bit 1: LHS = true, RHS = false
--    bit 2: LHS = true, RHS = true
inductive AndObs where
  | lhsFalse | trueFalse | trueTrue
  deriving DecidableEq

def AndObs.bit : AndObs → Nat
  | .lhsFalse => 0
  | .trueFalse => 1
  | .trueTrue => 2

def AndObs.origResult : AndObs → Bool
  | .lhsFalse => false
  | .trueFalse => false
  | .trueTrue => true

-- Mutating `a && b` -> `a` (drop RHS): differs only on (true, false) (bit 1)
def AndObs.keepLhsResult : AndObs → Bool
  | .lhsFalse => false
  | .trueFalse => true
  | .trueTrue => true

theorem and_drop_rhs_pruning_sound (seen : BitVec 3) :
    (seen.getLsbD 1 = false) ↔
      (∀ o : AndObs, seen.getLsbD o.bit = true → o.origResult = o.keepLhsResult) := by
  constructor
  · intro h o ho
    cases o <;> simp [AndObs.bit, AndObs.origResult, AndObs.keepLhsResult] at *
    rw [h] at ho; contradiction
  · intro h
    cases h1 : seen.getLsbD 1
    · rfl
    · have := h .trueFalse h1
      simp [AndObs.origResult, AndObs.keepLhsResult] at this

-- 3. Short-circuiting logical OR: observed outcomes are:
--    bit 0: LHS = true (RHS not evaluated)
--    bit 1: LHS = false, RHS = true
--    bit 2: LHS = false, RHS = false
inductive OrObs where
  | lhsTrue | falseTrue | falseFalse
  deriving DecidableEq

def OrObs.bit : OrObs → Nat
  | .lhsTrue => 0
  | .falseTrue => 1
  | .falseFalse => 2

def OrObs.origResult : OrObs → Bool
  | .lhsTrue => true
  | .falseTrue => true
  | .falseFalse => false

-- Mutating `a || b` -> `a` (drop RHS): differs only on (false, true) (bit 1)
def OrObs.keepLhsResult : OrObs → Bool
  | .lhsTrue => true
  | .falseTrue => false
  | .falseFalse => false

theorem or_drop_rhs_pruning_sound (seen : BitVec 3) :
    (seen.getLsbD 1 = false) ↔
      (∀ o : OrObs, seen.getLsbD o.bit = true → o.origResult = o.keepLhsResult) := by
  constructor
  · intro h o ho
    cases o <;> simp [OrObs.bit, OrObs.origResult, OrObs.keepLhsResult] at *
    rw [h] at ho; contradiction
  · intro h
    cases h1 : seen.getLsbD 1
    · rfl
    · have := h .falseTrue h1
      simp [OrObs.origResult, OrObs.keepLhsResult] at this

-- 4. Condition constant pruning (boolMask: bit 0 = false seen, bit 1 = true seen)
theorem cond_const_true_pruning_sound (boolMask : BitVec 2) :
    (boolMask.getLsbD 0 = false) ↔
      (∀ b : Bool, boolMask.getLsbD (if b then 1 else 0) = true → b = true) := by
  constructor
  · intro h b hb
    cases b
    · revert h hb; bv_decide
    · rfl
  · intro h
    cases h0 : boolMask.getLsbD 0
    · rfl
    · have := h false h0
      contradiction

theorem cond_const_false_pruning_sound (boolMask : BitVec 2) :
    (boolMask.getLsbD 1 = false) ↔
      (∀ b : Bool, boolMask.getLsbD (if b then 1 else 0) = true → b = false) := by
  constructor
  · intro h b hb
    cases b
    · rfl
    · revert h hb; bv_decide
  · intro h
    cases h1 : boolMask.getLsbD 1
    · rfl
    · have := h true h1
      contradiction

-- 5. Elvis operator `a ?: b` -> `b` pruning:
--    The runtime probe sets diffMask bit 0 whenever a != null (`lhs.isSome`).
--    If bit 0 is clear across all observed evaluations (and no exception/side effect occurred),
--    `a ?: b` agreed with `b` on every observed evaluation.
structure ElvisObs (α : Type) where
  lhs : Option α
  rhs : α

def ElvisObs.orig {α : Type} (o : ElvisObs α) : α :=
  o.lhs.getD o.rhs

def ElvisObs.mutant {α : Type} (o : ElvisObs α) : α :=
  o.rhs

def elvisDiffBit {α : Type} (seen : List (ElvisObs α)) : Bool :=
  seen.any (fun o => o.lhs.isSome)

theorem elvis_diff_bit_sound {α : Type} (seen : List (ElvisObs α))
    (h : elvisDiffBit seen = false) :
    ∀ o ∈ seen, o.orig = o.mutant := by
  intro o ho
  have hn : o.lhs.isSome = false := by
    cases hs : o.lhs.isSome
    · rfl
    · have : elvisDiffBit seen = true := List.any_eq_true.mpr ⟨o, ho, hs⟩
      rw [h] at this
      contradiction
  cases hl : o.lhs with
  | none => simp [ElvisObs.orig, ElvisObs.mutant, hl]
  | some v => simp [hl] at hn

end TmtKotlin
