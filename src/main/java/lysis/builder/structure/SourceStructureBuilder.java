package lysis.builder.structure;

import java.util.HashSet;
import java.util.LinkedList;
import java.util.Stack;

import lysis.builder.structure.SwitchBlock.Case;
import lysis.instructions.LConstant;
import lysis.instructions.LInstruction;
import lysis.instructions.Opcode;
import lysis.lstructure.LBlock;
import lysis.nodes.NodeBlock;
import lysis.nodes.NodeGraph;
import lysis.nodes.NodeList;
import lysis.nodes.NodeType;
import lysis.nodes.types.DJump;
import lysis.nodes.types.DJumpCondition;
import lysis.nodes.types.DNode;
import lysis.nodes.types.DStore;
import lysis.nodes.types.DSwitch;
import lysis.nodes.types.DUnary;
import lysis.nodes.types.DUse;
import lysis.sourcepawn.SPOpcode;

public class SourceStructureBuilder {
	private NodeGraph graph_;
	private Stack<NodeBlock> joinStack_ = new Stack<NodeBlock>();
	// The block after the innermost loop.
	private NodeBlock loopExit_;
	private HashSet<NodeBlock> labels_ = new HashSet<NodeBlock>();

	public SourceStructureBuilder(NodeGraph graph) {
		graph_ = graph;
	}

	private void pushScope(NodeBlock block) {
		joinStack_.push(block);
	}

	private NodeBlock popScope() {
		return joinStack_.pop();
	}

	private boolean isJoin(NodeBlock block) {
		for (int i = joinStack_.size() - 1; i >= 0; i--) {
			if (joinStack_.elementAt(i) == block)
				return true;
		}
		return false;
	}

	private static boolean HasSharedTarget(NodeBlock pred, DJumpCondition jcc) {
		NodeBlock trueTarget = BlockAnalysis.EffectiveTarget(jcc.trueTarget());
		if (trueTarget.lir().numPredecessors() == 1)
			return false;
		// The true target points to the backedge of the loop. There is no logic chain
		// in here.
		if (trueTarget.lir().loop() != null && trueTarget.lir().loop().backedge() == trueTarget.lir())
			return false;
		if (pred.lir().idominated().length > 3)
			return BlockAnalysis.ConstantSettingTarget(jcc.trueTarget()) != null;

		// Hack... sniff out the case we care about, the true target
		// probably having a conditional.
		if (trueTarget.lir().instructions().length == 2 && trueTarget.lir().instructions()[0].op() == Opcode.Constant
				&& trueTarget.lir().instructions()[1].op() == Opcode.Jump) {
			return true;
		}

		// Because of edge splitting, there will always be at least 4
		// dominators for the immediate dominator of a shared block.
		return false;
	}

	private static boolean IsTruthy(NodeBlock constantTarget) {
		return ((LConstant) constantTarget.lir().instructions()[0]).val() == 1;
	}

	// jump on true -> 1 == a || b
	// jump on false -> 0 == a && b
	// jump on false -> 1 == !a || !b
	// jump on true -> 0 == !a && !b
	private static LogicOperator ToLogicOp(DJumpCondition jcc) {
		return IsTruthy(BlockAnalysis.ConstantSettingTarget(jcc.trueTarget())) ? LogicOperator.Or : LogicOperator.And;
	}

	private static boolean IsNegated(DJumpCondition jcc) {
		NodeBlock target = BlockAnalysis.ConstantSettingTarget(jcc.trueTarget());
		return target != null && (jcc.spop() == SPOpcode.jnz) != IsTruthy(target);
	}

	// Is the result of the logic chain ending in |join| negated before it's tested?
	private static boolean IsResultNegated(NodeBlock join) {
		return IsNegated((DJumpCondition) join.nodes().last()) != (join.lir().instructions()[0].op() == Opcode.Unary);
	}

	private static NodeBlock SingleTarget(NodeBlock block) {
		DJump jump = (DJump) block.nodes().last();
		return jump.target();
	}

	private static void AssertInnerJoinValidity(NodeBlock join, NodeBlock earlyExit) {
		DJumpCondition jcc = (DJumpCondition) join.nodes().last();
		assert (BlockAnalysis.EffectiveTarget(jcc.trueTarget()) == earlyExit);
	}

	private LinkedList<Object> buildLogicChain(NodeBlock block, NodeBlock earlyExitStop, NodeBlock start) {
		LinkedList<Object> retValue = new LinkedList<>();
		retValue.add(null); // join
		retValue.add(null); // LogicChain return

		DJumpCondition jcc = (DJumpCondition) block.nodes().last();
		LogicChain chain = new LogicChain(ToLogicOp(jcc));

		// Grab the true target, which will be either the "1" or "0"
		// branch of the AND/OR expression.
		NodeBlock earlyExit = BlockAnalysis.EffectiveTarget(jcc.trueTarget());

		NodeBlock exprBlock = block;
		do {
			do {
				DJumpCondition childJcc = (DJumpCondition) exprBlock.nodes().last();
				if (BlockAnalysis.EffectiveTarget(childJcc.trueTarget()) != earlyExit) {
					// Parse a sub-expression.
					LinkedList<Object> listRet = buildLogicChain(exprBlock, earlyExit, start);
					LogicChain rhs = (LogicChain) listRet.get(1);
					NodeBlock innerJoin = (NodeBlock) listRet.get(0);
					AssertInnerJoinValidity(innerJoin, earlyExit);
					exprBlock = innerJoin;
					childJcc = (DJumpCondition) exprBlock.nodes().last();
					chain.append(rhs, IsResultNegated(exprBlock));
				} else {
					chain.append(exprBlock == start ? null : exprBlock, childJcc.getOperand(0), IsNegated(childJcc));
				}
				exprBlock = childJcc.falseTarget();
			} while (exprBlock.nodes().last().type() == NodeType.JumpCondition);

			// |a ? b : true| is the same as |!a || b|, so |b| is the last part of the sequence.
			if (BlockAnalysis.ConstantSettingTarget(exprBlock) == null) {
				DStore result = (DStore) exprBlock.nodes().last().prev();
				exprBlock.nodes().remove(result);
				chain.append(exprBlock, result.getOperand(1), false);
			}

			do {
				// We have reached the end of a sequence - a block containing
				// a Constant and a Jump to the join point of the sequence.

				// The next block is the join point.
				NodeBlock condBlock = SingleTarget(exprBlock);

				retValue.set(0, condBlock);

				// If the cond block is the tagret of the early stop, we've
				// gone a tad too far. This is the case for a simple
				// expression like (a && b) || c.
				if (earlyExitStop != null && SingleTarget(earlyExitStop) == condBlock) {
					retValue.set(1, chain);
					return retValue;
				}

				// The logic chain ends here if there isn't another condition testing its result.
				LInstruction[] test = condBlock.lir().instructions();
				if (test[test[0].op() == Opcode.Unary ? 1 : 0].op() != Opcode.JumpCondition) {
					retValue.set(1, chain);
					return retValue;
				}

				DJumpCondition condJcc = (DJumpCondition) condBlock.nodes().last();

				// If the true connects back to the early exit stop, we're
				// done.
				if (BlockAnalysis.EffectiveTarget(condJcc.trueTarget()) == earlyExitStop) {
					retValue.set(1, chain);
					return retValue;
				}

				// If the true target does not have a shared target, we're
				// done parsing the whole logic chain.
				if (!HasSharedTarget(condBlock, condJcc)) {
					retValue.set(1, chain);
					return retValue;
				}

				// Otherwise, there is another link in the chain. This link
				// joins the existing chain to a new subexpression, which
				// actually starts hanging off the false branch of this
				// conditional.
				earlyExit = BlockAnalysis.EffectiveTarget(condJcc.trueTarget());

				// Build the right-hand side of the expression.
				LinkedList<Object> listRet = buildLogicChain(condJcc.falseTarget(), earlyExit, start);
				LogicChain rhs = (LogicChain) listRet.get(1);
				NodeBlock innerJoin = (NodeBlock) listRet.get(0);

				// The right-hand side either ends the expression too, or its result is
				// tested to reach the early exit and the expression may continue.
				boolean ends = innerJoin == SingleTarget(earlyExit);

				// Build the full expression.
				LogicChain root = new LogicChain(ToLogicOp(condJcc));
				root.append(chain, IsResultNegated(condBlock));
				root.append(rhs, !ends && IsResultNegated(innerJoin));
				chain = root;

				if (!ends) {
					AssertInnerJoinValidity(innerJoin, earlyExit);
					NodeBlock next = ((DJumpCondition) innerJoin.nodes().last()).falseTarget();
					if (next.nodes().last().type() == NodeType.JumpCondition) {
						exprBlock = next;
						break;
					}
				}

				// Finally, the new expression block is always the early exit
				// block. It's on the "trueTarget" edge of the expression,
				// whereas incoming into this loop it's on the "falseTarget"
				// edge, but this does not matter.
				exprBlock = earlyExit;
			} while (true);
		} while (true);
	}

	// Does jumping to this block leave the current loop?
	private boolean isBreak(NodeBlock target) {
		NodeBlock exit = BlockAnalysis.EffectiveTargetNoLoop(loopExit_);
		// Labels are reached using |goto|.
		return exit != null && BlockAnalysis.EffectiveTargetNoLoop(target) == exit
				&& exit.nodes().first().type() != NodeType.Label;
	}

	private boolean isBreakArm(NodeBlock arm) {
		return BlockAnalysis.GetEmptyTarget(arm) != null && isBreak(arm);
	}

	// Without a |break| the third dominated block is where both arms meet again.
	private boolean hasJoin(NodeBlock block) {
		LBlock[] idominated = block.lir().idominated();
		return idominated.length > 2 && !isBreak(graph_.blocks(idominated[2].id()));
	}

	private NodeBlock findJoinOfSimpleIf(NodeBlock block, DJumpCondition jcc) {
		assert (block.nodes().last() == jcc);
		assert (block.lir().idominated()[0] == jcc.falseTarget().lir()
				|| block.lir().idominated()[0] == jcc.trueTarget().lir());
		assert (block.lir().idominated()[1] == jcc.falseTarget().lir()
				|| block.lir().idominated()[1] == jcc.trueTarget().lir());
		if (!hasJoin(block)) {
			NodeBlock trueTarget = BlockAnalysis.EffectiveTargetNoLoop(jcc.trueTarget());
			if (trueTarget != null && jcc.trueTarget() != trueTarget)
				return jcc.trueTarget();
			NodeBlock falseTarget = BlockAnalysis.EffectiveTargetNoLoop(jcc.falseTarget());
			if (falseTarget != null && jcc.falseTarget() != falseTarget)
				return jcc.falseTarget();
			return null;
		}
		return graph_.blocks(block.lir().idominated()[2].id());
	}

	// Finds the store to the temporary that holds the result of the logic chain ending in |join|.
	private DStore findLogicResult(NodeBlock join) {
		NodeBlock pred = graph_.blocks(join.lir().getPredecessor(0).id());
		for (NodeList.iterator iter = pred.nodes().begin(); iter.more(); iter.next()) {
			if (iter.node().type() != NodeType.Store)
				continue;
			DStore store = (DStore) iter.node();
			if (store.getOperand(0).type() == NodeType.TempName)
				return store;
		}
		return null;
	}

	// Returns null if the value is used more than once.
	private static DNode findOnlyReader(DNode value) {
		DNode reader = null;
		for (DUse use : value.uses()) {
			if (use.node().type() == NodeType.Store && use.index() == 0)
				continue;
			if (reader != null)
				return null;
			reader = use.node();
		}
		return reader;
	}

	private ControlBlock traverseComplexIf(NodeBlock block, DJumpCondition jcc) {
		// Degenerate case: using || or &&, or any combination thereof,
		// will generate a chain of n+1 conditional blocks, where each
		// |n| has a target to a shared "success" block, setting a
		// phony variable. We decompose this giant mess into the intended
		// sequence of expressions.
		LinkedList<Object> listRet = buildLogicChain(block, null, block);
		LogicChain chain = (LogicChain) listRet.get(1);
		NodeBlock join = (NodeBlock) listRet.get(0);

		DStore result = findLogicResult(join);

		// Complex if with no body. Someone wants to fool us?
		// if(cond && !cond) {}
		if (result == null)
			return new IfBlock(block, false, chain, null, null, traverseJoin(join));

		DNode temp = result.getOperand(0);
		DNode reader = findOnlyReader(temp);
		DNode last = join.nodes().last();

		// if(!(cond1 && cond2))
		boolean invert = false;
		if (reader != null && reader.type() == NodeType.Unary && ((DUnary) reader).spop() == SPOpcode.not
				&& findOnlyReader(reader) == last && last.type() == NodeType.JumpCondition) {
			reader = last;
			invert = true;
		}

		// complex return conditions
		// return cond1 && cond2;
		if (reader == last && last.type() == NodeType.Return)
			return new ReturnBlock(block, chain);

		if (reader != last || last.type() != NodeType.JumpCondition) {
			// LogicChain assigned to a variable?
			// new bla = cond1 && cond2;
			DNode first = join.nodes().first();
			if (reader == first && first.type() == NodeType.Store) {
				((DStore) first).setLogicChain(chain);
			} else {
				// It's part of a bigger expression, e.g. a call argument. Assign it to the temporary first.
				for (DNode node : new DNode[] { temp, result }) {
					node.block().nodes().remove(node);
					node.setBlock(join);
					join.nodes().insertBefore(first, node);
				}
				result.setLogicChain(chain);
			}
			return new StatementBlock(block, traverseBlock(join));
		}

		// The join block isn't printed, so keep its declarations.
		while (join.nodes().first() != last) {
			DNode declaration = join.nodes().first();
			join.nodes().remove(declaration);
			block.prepend(declaration);
		}

		DJumpCondition finalJcc = (DJumpCondition) join.nodes().last();
		assert (finalJcc.spop() == SPOpcode.jzer);

		// The final conditional should have the normal dominator
		// properties: 2 or 3 idoms, depending on the number of arms.
		// Because of critical edge splitting, we may have 3 idoms
		// even if there are only actually two arms.
		NodeBlock joinBlock = findJoinOfSimpleIf(join, finalJcc);

		// If an AND chain reaches its end, the result is 1. jzer tests
		// for zero, so this is effectively testing (!success).
		// If an OR expression reaches its end, the result is 0. jzer
		// tests for zero, so this is effectively testing if (failure).
		//
		// In both cases, the true target represents a failure, so flip
		// the targets around.
		NodeBlock trueBlock = finalJcc.falseTarget();
		NodeBlock falseBlock = finalJcc.trueTarget();

		if (!hasJoin(join)) {
			ControlBlock unjoined = traverseUnjoinedIf(block, invert, chain, trueBlock, falseBlock);
			if (unjoined != null)
				return unjoined;
		}
		if (joinBlock == null)
			joinBlock = falseBlock;

		// If the false target is equivalent to the join point, eliminate
		// it.
		if (falseBlock == joinBlock)
			falseBlock = null;

		// If the true target is equivalent to the join point, promote
		// the false target to the true target and undo the inversion.
		if (trueBlock == joinBlock) {
			trueBlock = falseBlock;
			falseBlock = null;
			invert ^= true;
		}

		if (!hasJoin(join) || BlockAnalysis.EffectiveTarget(falseBlock) == joinBlock) {
			if (hasJoin(join))
				joinBlock = BlockAnalysis.EffectiveTarget(falseBlock);

			// One-armed structure.
			pushScope(joinBlock);
			ControlBlock trueArm1 = traverseBlock(trueBlock);
			popScope();

			ControlBlock joinArm1 = traverseJoin(joinBlock);
			return new IfBlock(block, invert, chain, trueArm1, joinArm1);
		}

		// assert(join.lir().idominated().length == 3);

		pushScope(joinBlock);
		ControlBlock trueArm2 = traverseBlock(trueBlock);
		ControlBlock falseArm = traverseBlock(falseBlock);
		popScope();

		ControlBlock joinArm2 = traverseJoin(joinBlock);
		return new IfBlock(block, invert, chain, trueArm2, falseArm, joinArm2);
	}

	// Can control flow continue after this structure?
	private static boolean FallsThrough(ControlBlock block) {
		if (block == null)
			return true;
		switch (block.type()) {
		case Return:
		case Goto:
			return false;
		case Statement: {
			StatementBlock statement = (StatementBlock) block;
			return statement.exit() == null && FallsThrough(statement.next());
		}
		case If: {
			IfBlock if_ = (IfBlock) block;
			if (if_.join() != null)
				return FallsThrough(if_.join());
			return if_.falseArm() == null || FallsThrough(if_.trueArm()) || FallsThrough(if_.falseArm());
		}
		case WhileLoop:
		case DoWhileLoop:
			return FallsThrough(((WhileLoop) block).join());
		case Switch:
			return FallsThrough(((SwitchBlock) block).join());
		default:
			return true;
		}
	}

	// Does this block only jump to where control flow continues anyway?
	private boolean isEmptyArm(NodeBlock arm) {
		if (BlockAnalysis.GetEmptyTarget(arm) == null)
			return false;
		NodeBlock next = joinStack_.isEmpty() ? null : joinStack_.peek();
		NodeBlock target = BlockAnalysis.EffectiveTargetNoLoop(arm);
		return next == null || target == null || target == BlockAnalysis.EffectiveTargetNoLoop(next);
	}

	// The arms don't have a join block of their own. If the first arm terminates
	// control flow, use the other one as a join point. Otherwise they both leave to
	// some outer join point and the second arm has to be an |else|.
	private ControlBlock traverseUnjoinedIf(NodeBlock block, boolean invert, LogicChain chain, NodeBlock trueTarget,
			NodeBlock falseTarget) {
		if (isBreakArm(falseTarget) && !isBreakArm(trueTarget))
			return traverseUnjoinedIf(block, !invert, chain, falseTarget, trueTarget);
		if (!isBreakArm(trueTarget) && (isEmptyArm(trueTarget) || isEmptyArm(falseTarget)))
			return null;

		ControlBlock trueArm = traverseBlock(trueTarget);
		if (FallsThrough(trueArm))
			return new IfBlock(block, invert, chain, trueArm, traverseBlock(falseTarget), null);
		return new IfBlock(block, invert, chain, trueArm, traverseJoin(falseTarget));
	}

	private ControlBlock traverseIf(NodeBlock block, DJumpCondition jcc) {
		if (HasSharedTarget(block, jcc))
			return traverseComplexIf(block, jcc);

		NodeBlock trueTarget = (jcc.spop() == SPOpcode.jzer) ? jcc.falseTarget() : jcc.trueTarget();
		NodeBlock falseTarget = (jcc.spop() == SPOpcode.jzer) ? jcc.trueTarget() : jcc.falseTarget();
		NodeBlock joinTarget = findJoinOfSimpleIf(block, jcc);

		if (!hasJoin(block)) {
			ControlBlock unjoined = traverseUnjoinedIf(block, false, null, trueTarget, falseTarget);
			if (unjoined != null)
				return unjoined;
		}
		if (joinTarget == null)
			joinTarget = falseTarget;

		// If the false target is equivalent to the join point, eliminate
		// it.
		if (falseTarget == joinTarget || BlockAnalysis.EffectiveTargetNoLoop(falseTarget) == joinTarget)
			falseTarget = null;

		// If the true target is equivalent to the join point, promote
		// the false target to the true target and undo the inversion.
		boolean invert = false;
		if (trueTarget == joinTarget || BlockAnalysis.EffectiveTargetNoLoop(trueTarget) == joinTarget) {
			trueTarget = falseTarget;
			falseTarget = null;
			invert ^= true;
		}

		if (BlockAnalysis.EffectiveTargetNoLoop(trueTarget) == null)
			trueTarget = null;

		if (BlockAnalysis.EffectiveTargetNoLoop(joinTarget) == null) {
			trueTarget = joinTarget;
			joinTarget = null;
			invert ^= true;
		}

		// If there is always a true target and a join target.
		ControlBlock trueArm = null;
		// TODO empty if / no true target?
		if (trueTarget != null) {
			pushScope(joinTarget);
			trueArm = traverseBlock(trueTarget);
			popScope();
		}

		ControlBlock joinArm = traverseJoin(joinTarget);
		if (falseTarget == null)
			return new IfBlock(block, invert, trueArm, joinArm);

		pushScope(joinTarget);
		ControlBlock falseArm = traverseBlock(falseTarget);
		popScope();

		return new IfBlock(block, invert, trueArm, falseArm, joinArm);
	}

	private LinkedList<Object> findLoopJoinAndBody(NodeBlock header, NodeBlock effectiveHeader) {
		assert (effectiveHeader.lir().numSuccessors() >= 1);

		LinkedList<Object> retList = new LinkedList<>();
		retList.add(null); // ControlType controlType = null;
		retList.add(null); // NodeBlock join = null;
		retList.add(null); // NodeBlock body = null;
		retList.add(null); // NodeBlock cond = null;

		LBlock succ1 = effectiveHeader.lir().getSuccessor(0);
		LBlock succ2 = null;
		// We only have one successor, if the last node is a Jump instead of a
		// JumpCondition.
		if (effectiveHeader.lir().numSuccessors() == 2) {
			succ2 = effectiveHeader.lir().getSuccessor(1);
		}

		if (succ1.loop() == header.lir() && succ2 == null
				|| (succ2 != null && (succ1.loop() != header.lir() || succ2.loop() != header.lir()))) {
			assert (succ1.loop() == header.lir() || (succ2 != null && succ2.loop() == header.lir()));
			if (succ1.loop() != header.lir()) {
				retList.set(1, graph_.blocks(succ1.id()));
				retList.set(2, succ2 != null ? graph_.blocks(succ2.id()) : null);
			} else {
				retList.set(1, succ2 != null ? graph_.blocks(succ2.id()) : null);
				retList.set(2, graph_.blocks(succ1.id()));
			}
			retList.set(3, header);

			// If this is a self-loop, it is more correct to decompose it
			// to a do-while loop. This may not be source accurate in the
			// case of something like |while (x);| but it catches many more
			// source-accurate cases.
			if (header == effectiveHeader && BlockAnalysis.GetEmptyTarget((NodeBlock) retList.get(2)) == header) {
				retList.set(2, null);
				retList.set(0, ControlType.DoWhileLoop);
				return retList;
			}

			retList.set(0, ControlType.WhileLoop);
			return retList;
		} else {
			// Neither successor of the header exits the loop, so this is
			// probably a do-while loop. For now, assume it's simple.
			// assert(header == effectiveHeader);
			LBlock backedge = header.lir().backedge();
			if (BlockAnalysis.GetEmptyTarget(graph_.blocks(backedge.id())) == header) {
				// Skip an empty block sitting in between the backedge and
				// the condition.
				// shortcut: a goto can jump there from several places, check all of them if a loop
				// gets the wrong condition.
				backedge = backedge.getPredecessor(0);
			}

			assert (backedge.numSuccessors() == 1 || backedge.numSuccessors() == 2);
			succ1 = backedge.getSuccessor(0);
			if (backedge.numSuccessors() > 1)
				succ2 = backedge.getSuccessor(1);
			else
				succ2 = null;

			retList.set(2, header);
			retList.set(3, graph_.blocks(backedge.id()));
			if (succ1.loop() != header.lir()) {
				retList.set(1, graph_.blocks(succ1.id()));
			} else if (succ2 != null && succ2.loop() != header.lir()) {
				retList.set(1, graph_.blocks(succ2.id()));
			} else {
				retList.set(1, null);
			}
			retList.set(0, ControlType.DoWhileLoop);
			return retList;
		}
	}

	private ControlBlock traverseLoop(NodeBlock block) {
		DNode last = block.nodes().last();

		NodeBlock effectiveHeader = block;
		LogicChain chain = null;
		if (last.type() == NodeType.JumpCondition) {
			DJumpCondition jcc = (DJumpCondition) last;
			if (HasSharedTarget(block, jcc)) {
				LinkedList<Object> listRet = buildLogicChain(block, null, block);
				chain = (LogicChain) listRet.get(1);
				effectiveHeader = (NodeBlock) listRet.get(0);
			}
		}

		last = effectiveHeader.nodes().last();

		if (last.type() == NodeType.Switch) {
			// Everything after the switch is part of the loop too.
			NodeBlock outerExit = loopExit_;
			loopExit_ = null;
			pushScope(block);
			SwitchBlock switchBlock = (SwitchBlock) traverseSwitch(block, (DSwitch) last);
			popScope();
			loopExit_ = outerExit;
			return new WhileLoop(ControlType.DoWhileLoop, effectiveHeader, switchBlock, null);
		}

		assert (last.type() == NodeType.JumpCondition || last.type() == NodeType.Jump);

		if (last.type() == NodeType.JumpCondition || last.type() == NodeType.Jump) {
			// Assert that the backedge is a straight jump.
			assert (BlockAnalysis.GetSingleTarget(graph_.blocks(block.lir().backedge().id())) == block);

			LinkedList<Object> byValueWorkaround = findLoopJoinAndBody(block, effectiveHeader);
			ControlType type = (ControlType) byValueWorkaround.get(0);
			NodeBlock join = (NodeBlock) byValueWorkaround.get(1);
			NodeBlock body = (NodeBlock) byValueWorkaround.get(2);
			NodeBlock cond = (NodeBlock) byValueWorkaround.get(3);

			// ControlType type = findLoopJoinAndBody(block, effectiveHeader, join, body,
			// cond);
			ControlBlock joinArm = null;
			if (join != null)
				joinArm = traverseJoin(join);

			ControlBlock bodyArm = null;
			if (body != null) {
				NodeBlock outerExit = loopExit_;
				loopExit_ = join != null || joinStack_.isEmpty() ? join : joinStack_.peek();
				pushScope(block);
				pushScope(cond);
				bodyArm = traverseBlockNoLoop(body);
				popScope();
				popScope();
				loopExit_ = outerExit;
			}

			if (chain != null && type != ControlType.DoWhileLoop)
				return new WhileLoop(type, block, chain, bodyArm, joinArm);
			return new WhileLoop(type, cond, bodyArm, joinArm);
		}

		return null;
	}

	private ControlBlock traverseSwitch(NodeBlock block, DSwitch switch_) {
		LinkedList<LBlock> dominators = new LinkedList<LBlock>();
		for (int i = 0; i < block.lir().idominated().length; i++)
			dominators.add(block.lir().idominated()[i]);

		dominators.remove(switch_.defaultCase());
		for (int i = 0; i < switch_.numCases(); i++)
			dominators.remove(switch_.getCase(i).target);

		NodeBlock join = null;
		if (dominators.size() > 0) {
			assert (dominators.size() == 1);
			join = graph_.blocks(dominators.get(dominators.size() - 1).id());
		}

		// Don't run over blocks again, we've already passed before the switch.
		ControlBlock joinArm = null;
		if (join != null && BlockAnalysis.EffectiveTarget(join).lir().id() > block.lir().id())
			joinArm = traverseJoin(join);

		pushScope(block);
		pushScope(join);
		LinkedList<Case> cases = new LinkedList<SwitchBlock.Case>();
		NodeBlock defaultBlock = graph_.blocks(switch_.defaultCase().id());
		ControlBlock defaultArm = null;
		if (!isJoin(defaultBlock))
			defaultArm = traverseBlock(defaultBlock);
		pushScope(defaultBlock);
		pushScope(join);
		for (int i = 0; i < switch_.numCases(); i++) {
			ControlBlock arm = traverseBlock(graph_.blocks(switch_.getCase(i).target.id()));
			cases.add(new SwitchBlock.Case(switch_.getCase(i).values(), arm));
		}
		popScope();
		popScope();
		popScope();
		popScope();

		return new SwitchBlock(block, defaultArm, cases, joinArm);
	}

	// Jumping to the header of a loop is a |continue|, unless that's where control
	// flow ends up anyway.
	private String findContinue(NodeBlock target) {
		if (target.lir().backedge() == null)
			return null;
		NodeBlock next = joinStack_.peek();
		return next != null && next != target && BlockAnalysis.EffectiveTargetNoLoop(next) != target ? "continue" : null;
	}

	private ControlBlock traverseJoin(NodeBlock block) {
		if (isJoin(block))
			return null;
		return traverseBlock(block);
	}

	private ControlBlock traverseBlockNoLoop(NodeBlock block) {
		DNode last = block.nodes().last();

		if (last.type() == NodeType.JumpCondition)
			return traverseIf(block, (DJumpCondition) last);

		if (last.type() == NodeType.Jump) {
			DJump jump = (DJump) last;
			// NodeBlock target = BlockAnalysis.EffectiveTarget(jump.target());
			NodeBlock target = jump.target();

			// This jumps to a |goto| target.
			if (target.nodes().first().type() == NodeType.Label) {
				LInstruction[] ins = block.lir().instructions();
				// Make sure this is a jump emitted by the compiler,
				// not introduced when splitting up the block graph.
				if (ins[ins.length - 1].op() == Opcode.Jump)
					return new GotoBlock(block, target);
			}

			if (isBreak(target))
				return new StatementBlock(block, null, "break");

			if (isJoin(target))
				return new StatementBlock(block, null, findContinue(target));

			// Labels can only be printed once.
			if (target.nodes().first().type() == NodeType.Label && !labels_.add(target))
				return new GotoBlock(block, target);

			return new StatementBlock(block, traverseBlock(target));
		}

		if (last.type() == NodeType.Switch)
			return traverseSwitch(block, (DSwitch) last);

		assert (last.type() == NodeType.Return);
		return new ReturnBlock(block);
	}

	private ControlBlock traverseBlock(NodeBlock block) {
		if (block.lir().backedge() != null)
			return traverseLoop(block);

		return traverseBlockNoLoop(block);
	}

	public ControlBlock build() {
		return traverseBlock(graph_.blocks(0));
	}
}
