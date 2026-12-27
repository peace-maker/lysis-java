package lysis.nodes;

import lysis.nodes.types.DBinary;
import lysis.nodes.types.DDeclareLocal;
import lysis.nodes.types.DGlobal;
import lysis.nodes.types.DIncDec;
import lysis.nodes.types.DNode;
import lysis.nodes.types.DTempName;
import lysis.nodes.types.DUse;
import lysis.sourcepawn.SPOpcode;

public class NodeRenamer {
	private NodeGraph graph_;

	// Check for array cells that are changed and used at once.
	private static boolean inlineIncDec(NodeBlock block, DNode address, DNode user1, DNode user2) throws Exception {
		DNode first = address.next();
		while (first != user1 && first != user2) {
			if (first.type() == NodeType.Sentinel)
				return false;
			first = first.next();
		}

		DNode second = first == user1 ? user2 : user1;
		boolean postfix = first.type() == NodeType.Load && second.type() == NodeType.IncDec;
		if (!postfix && (first.type() != NodeType.IncDec || second.type() != NodeType.Load))
			return false;

		DIncDec incdec = (DIncDec) (postfix ? second : first);
		DNode load = postfix ? first : second;
		if (incdec.block() != block || load.uses().size() != 1 || load.uses().getFirst().node().block() != block)
			return false;

		incdec.setPostfix(postfix);
		load.replaceAllUsesWith(incdec);
		block.nodes().remove(incdec);
		return true;
	}

	// Check for variables that are changed right after their old value was read
	// buffers[total++]
	private static boolean isPostIncDec(NodeBlock block, DNode node) throws Exception {
		return node.type() == NodeType.Load && node.next().type() == NodeType.IncDec
				&& isOnlyRead(block, node, node.next());
	}

	// Check for conditions that start by changing a variable
	// while (++i < 5)
	private static boolean isPreIncDec(NodeBlock block, DNode node) throws Exception {
		if (node != block.nodes().first() || node.next().type() != NodeType.Load
				|| !isOnlyRead(block, node.next(), node))
			return false;
		DNode user = node.next();
		while (user.uses().size() == 1)
			user = user.uses().getFirst().node();
		return user.type() == NodeType.JumpCondition;
	}

	private static boolean isOnlyRead(NodeBlock block, DNode load, DNode incdec) throws Exception {
		if (load.uses().size() != 1 || load.uses().getFirst().node().block() != block)
			return false;
		DNode read = load.getOperand(0);
		DNode changed = incdec.getOperand(0);
		return read == changed || read.type() == NodeType.Global && changed.type() == NodeType.Global
				&& ((DGlobal) read).var() == ((DGlobal) changed).var();
	}

	private void renameBlock(NodeBlock block) throws Exception {
		for (NodeList.iterator iter = block.nodes().begin(); iter.more();) {
			DNode node = iter.node();
			switch (node.type()) {
			case TempName:
			case Jump:
			case JumpCondition:
			case Store:
			case Return:
			case DeclareStatic:
			case Switch:
			case GenArray:
			case Label: {
				iter.next();
				continue;
			}

			case IncDec: {
				if (isPreIncDec(block, node)) {
					((DIncDec) node).setPostfix(false);
					node.next().replaceAllUsesWith(node);
					block.nodes().remove(iter);
					block.nodes().remove(iter);
				} else {
					iter.next();
				}
				continue;
			}

			case DeclareLocal: {
				DDeclareLocal decl = (DDeclareLocal) node;
				if (decl.var() == null) {
					if (decl.uses().size() <= 1
							&& (decl.value() == null || decl.value().type() != NodeType.InlineArray)) {
						// This was probably just a stack temporary.
						if (decl.uses().size() == 1) {
							DUse use = decl.uses().getFirst();
							if (use.node().type() == NodeType.Load && decl.value() != null
									&& decl.value().type() == NodeType.Constant)
								use.node().replaceAllUsesWith(decl.value());
							else
								use.node().replaceOperand(use.index(), decl.value());
						}
						block.nodes().remove(iter);
						continue;
					}
					DTempName name = new DTempName(graph_.tempName());
					node.replaceAllUsesWith(name);
					name.init(decl.value());
					block.nodes().replace(iter, name);
				}
				iter.next();
				continue;
			}

			case SysReq:
			case Call: {
				// Calls are statements or expressions, so we can't
				// remove them if they have no uses.
				if (node.uses().size() <= 1) {
					if (node.uses().size() == 1)
						block.nodes().remove(iter);
					else
						iter.next();
					continue;
				}
				break;
			}

			case Global:
			case Constant: {
				// Constants can be deeply copied.
				block.nodes().remove(iter);
				continue;
			}

			default: {
				if (isPostIncDec(block, node)) {
					node.replaceAllUsesWith(node.next());
					block.nodes().remove(iter);
					block.nodes().remove(iter);
					continue;
				}

				if (node.uses().size() <= 1) {
					// This node has one or zero uses, so instead of
					// renaming it, we remove it from the instruction
					// stream. This way the source printer will deep-
					// print it instead of using its 'SSA' name.
					block.nodes().remove(iter);
					continue;
				}

				break;
			}
			}

			// Check for assignments in binary expressions
			// while ((ent = FindEntityByClassname(ent, "*")) != -1) ..
			// Avoid printing
			// new var1 = FindEntityByClassname(ent, "*");
			// ent = var1;
			// while (var1 != -1) ...
			if (node.uses().size() == 2) {
				// Only used in a store and in a binary expression?
				DUse firstUse = node.uses().get(0);
				DUse secondUse = node.uses().get(1);
				if (firstUse.node().type() == NodeType.Store && (secondUse.node().type() == NodeType.Binary
						|| secondUse.node().type() == NodeType.Unary
						|| secondUse.node().type() == NodeType.JumpCondition)) {
					secondUse.node().replaceOperand(secondUse.index(), firstUse.node());

					block.nodes().remove(firstUse.node());
					block.nodes().remove(iter);
					continue;
				}

				if (inlineIncDec(block, node, firstUse.node(), secondUse.node())) {
					block.nodes().remove(iter);
					continue;
				}

				// Check for doubled comparisons like
				// if(0 < a < 10)
				// They're compiled as
				// new var1 = a;
				// if(var1 > 10 & 0 < var1)
				if (firstUse.node().type() == NodeType.Binary && secondUse.node().type() == NodeType.Binary) {
					// See if they're both connected through a binary |and| expression
					if (firstUse.node().uses().size() == 1 && secondUse.node().uses().size() == 1
							&& firstUse.node().uses().get(0).node() == secondUse.node().uses().get(0).node()
							&& firstUse.node().uses().get(0).node().type() == NodeType.Binary) {
						DBinary connector = (DBinary) firstUse.node().uses().get(0).node();
						if (connector.spop() == SPOpcode.and) {
							assert (firstUse.index() == 1);
							// Replace with a "ternary" comparison chain
							DBinary leftSide = (DBinary) connector.rhs();
							DBinary rightSide = (DBinary) connector.lhs();

							leftSide.replaceOperand(1, rightSide);

							// Turn the operands around if the second comparison is MaxClients >= %var.
							if (secondUse.index() == 1) {
								SPOpcode invertedOP = rightSide.spop();
								switch (rightSide.spop()) {
								case jsleq: // <=
									invertedOP = SPOpcode.jsgeq; // >=
									break;
								case jsless: // <
									invertedOP = SPOpcode.jsgrtr; // >
									break;
								case jsgrtr: // >
									invertedOP = SPOpcode.jsless; // <
									break;
								case jsgeq: // >=
									invertedOP = SPOpcode.jsleq; // <=
									break;
								case sleq: // <=
									invertedOP = SPOpcode.sgeq; // >=
									break;
								case sless: // <
									invertedOP = SPOpcode.sgrtr; // >
									break;
								case sgrtr: // >
									invertedOP = SPOpcode.sless; // <
									break;
								case sgeq: // >=
									invertedOP = SPOpcode.sleq; // <=
									break;
								default:
									break;
								}

								DBinary rightInverted = new DBinary(invertedOP, rightSide.rhs(), rightSide.lhs());
								rightSide.replaceAllUsesWith(rightInverted);
								rightSide.removeFromUseChains();
							}

							// Hide that |and| expression
							connector.replaceAllUsesWith(leftSide);
							connector.removeFromUseChains();

							block.nodes().remove(rightSide);
							block.nodes().remove(connector);
							block.nodes().remove(iter);
							continue;
						}
					}
				}

			}

			// If we've reached here, the expression has more than one use
			// and we have to wrap it in some kind of name, lest we
			// duplicate it in the expression tree which may be illegal.
			DTempName replacement = new DTempName(graph_.tempName());
			node.replaceAllUsesWith(replacement);
			replacement.init(node);
			block.nodes().replace(iter, replacement);
			iter.next();
		}
	}

	public NodeRenamer(NodeGraph graph) {
		graph_ = graph;
	}

	public void rename() throws Exception {
		for (int i = 0; i < graph_.numBlocks(); i++)
			renameBlock(graph_.blocks(i));
	}
}
