package lysis.nodes;

import java.nio.charset.StandardCharsets;

import lysis.BitConverter;
import lysis.PawnFile;
import lysis.amxmodx.AMXModXFile;
import lysis.lstructure.Scope;
import lysis.lstructure.Signature;
import lysis.lstructure.Variable;
import lysis.nodes.types.DArrayRef;
import lysis.nodes.types.DBinary;
import lysis.nodes.types.DCall;
import lysis.nodes.types.DConstant;
import lysis.nodes.types.DDeclareLocal;
import lysis.nodes.types.DGenArray;
import lysis.nodes.types.DGlobal;
import lysis.nodes.types.DHeap;
import lysis.nodes.types.DInlineArray;
import lysis.nodes.types.DLoad;
import lysis.nodes.types.DMemCopy;
import lysis.nodes.types.DNode;
import lysis.nodes.types.DStore;
import lysis.nodes.types.DSysReq;
import lysis.nodes.types.DUse;
import lysis.sourcepawn.SPOpcode;
import lysis.types.CellType;
import lysis.types.PawnType;
import lysis.types.TypeSet;
import lysis.types.TypeUnit;

public class NodeAnalysis {
	public static void RemoveGuards(NodeGraph graph) throws Exception {
		for (int i = graph.numBlocks() - 1; i >= 0; i--) {
			NodeBlock block = graph.blocks(i);
			for (NodeList.reverse_iterator iter = block.nodes().rbegin(); iter.more();) {
				if (iter.node().guard()) {
					assert (iter.node().idempotent());
					iter.node().removeFromUseChains();
					block.nodes().remove(iter);
					continue;
				}
				iter.next();
			}
		}
	}

	private static void RemoveDeadCodeInBlock(NodeBlock block) throws Exception {
		for (NodeList.reverse_iterator iter = block.nodes().rbegin(); iter.more();) {
			if (iter.node().type() == NodeType.DeclareLocal) {
				DDeclareLocal decl = (DDeclareLocal) iter.node();
				if (decl.var() == null && (decl.uses().size() == 0 || (decl.uses().size() == 1
						&& decl.value() != null && decl.value().type() != NodeType.InlineArray))) {
					// This was probably just a stack temporary.
					if (decl.uses().size() == 1) {
						DUse use = decl.uses().getFirst();
						// This a onetime variable. Don't remove it, so we can keep the type info.
						if (decl.value() != null && (decl.value().type() == NodeType.Constant
								|| (decl.value().type() == NodeType.LocalRef && decl.value().getOperand(0) != null
										&& decl.value().getOperand(0).getOperand(0) != null
										&& decl.value().getOperand(0).getOperand(0).type() == NodeType.Constant))) {
							// use.node().replaceOperand(use.index(),
							// decl.value().getOperand(0).getOperand(0)); // Needs type info.
							iter.next();
							continue;
						} else
							use.node().replaceOperand(use.index(), decl.value());
					}
					iter.node().removeFromUseChains();
					block.nodes().remove(iter);
					continue;
				}
			}

			if ((iter.node().type() == NodeType.Store && iter.node().getOperand(0).type() == NodeType.Heap
					&& iter.node().getOperand(0).uses().size() == 1)) {
				iter.node().removeFromUseChains();
				block.nodes().remove(iter);
			}

			if (!iter.node().idempotent() || iter.node().guard() || iter.node().uses().size() > 0) {
				iter.next();
				continue;
			}

			iter.node().removeFromUseChains();
			block.nodes().remove(iter);
		}
	}

	// We rely on accurate use counts to rename nodes in a readable way,
	// so we provide a phase for updating use info.
	public static void RemoveDeadCode(NodeGraph graph) throws Exception {
		for (int i = graph.numBlocks() - 1; i >= 0; i--)
			RemoveDeadCodeInBlock(graph.blocks(i));
	}

	private static boolean IsFloat(TypeSet ts) {
		for (int i = 0; i < ts.numTypes(); i++) {
			TypeUnit tu = ts.types(i);
			if (tu.kind() == TypeUnit.Kind.Cell && tu.type().type() == CellType.Float)
				return true;
		}
		return false;
	}

	private static boolean IsArray(TypeSet ts) {
		if (ts == null)
			return false;
		if (ts.numTypes() != 1)
			return false;
		TypeUnit tu = ts.types(0);
		if (tu.kind() == TypeUnit.Kind.Array)
			return true;
		if (tu.kind() == TypeUnit.Kind.Reference) {
			// tu.inner().dims() <= tu2.inner().dims()!
			if (tu.inner().kind() == TypeUnit.Kind.Array && tu.inner().type() != null)
				return true;
		}

		return false;
	}

	// The first row of a multi-dimensional array is |x + x[0]|, without any index.
	private static boolean IsFirstRow(DNode load, DNode abase) throws Exception {
		if (load.type() != NodeType.Load)
			return false;
		DNode from = ((DLoad) load).from();
		if (from == abase)
			return IsArray(abase.typeSet()) || abase.type() == NodeType.ArrayRef || abase.type() == NodeType.Constant;
		if (from.type() != NodeType.ArrayRef)
			return false;
		DArrayRef aref = (DArrayRef) from;
		return aref.abase() == abase && aref.index().type() == NodeType.Constant
				&& ((DConstant) aref.index()).value() == 0;
	}

	private static DNode GuessArrayBase(DNode op1, DNode op2) {
		if (op1.usedAsArrayIndex())
			return op2;
		if (op2.usedAsArrayIndex())
			return op1;
		if (op1.type() == NodeType.ArrayRef || op1.type() == NodeType.LocalRef || IsArray(op1.typeSet())) {
			return op1;
		}
		if (op2.type() == NodeType.ArrayRef || op2.type() == NodeType.LocalRef || IsArray(op2.typeSet())) {
			return op2;
		}
		if (op1.type() == NodeType.Load) {
			DLoad load = (DLoad) op1;
			if (load.from().type() == NodeType.ArrayRef)
				return op1;
		}
		if (op2.type() == NodeType.Load) {
			DLoad load = (DLoad) op2;
			if (load.from().type() == NodeType.ArrayRef)
				return op2;
		}
		return null;
	}

	private static boolean IsReallyLikelyArrayCompute(DNode node, DNode abase) {
		if (abase.type() == NodeType.ArrayRef)
			return true;
		if (abase.type() == NodeType.Load) {
			DLoad load = (DLoad) abase;
			if (load.from().type() == NodeType.ArrayRef)
				return true;
		}
		if (IsArray(abase.typeSet()))
			return true;
		for (DUse use : node.uses()) {
			if (use.node().type() == NodeType.Store || use.node().type() == NodeType.Load)
				return true;
		}
		return false;
	}

	/*
	 * private static boolean IsArrayOpCandidate(DNode node) { if (node.type() ==
	 * NodeType.Load || node.type() == NodeType.Store) return true; if (node.type()
	 * == NodeType.Binary) { DBinary bin = (DBinary)node; return bin.spop() ==
	 * SPOpcode.add; } return false; }
	 */

	private static boolean ShouldOperantsBeSwitched(DNode abase, DNode index, DBinary binary) throws Exception {
		if (abase.type() != NodeType.Load || index.type() != NodeType.Load)
			return false;

		if (abase.getOperand(0) == index && index.getOperand(0).type() == NodeType.DeclareLocal) {
			// Make sure this binary is on the left side of the store?
			/*
			 * DBinary bin = binary; while(bin.uses().size() == 1 &&
			 * bin.uses().get(0).node().type() == NodeType.Binary) bin = (DBinary)
			 * bin.uses().get(0).node(); if(bin.uses().size() == 1 &&
			 * bin.uses().get(0).node().type() == NodeType.Store &&
			 * bin.uses().get(0).node().getOperand(0) == bin)
			 */
			return true;

		}
		return false;
	}

	// Arrays have no type without debug info. |x + 8| is still an array access if it's used as
	// an address, if x is indexed somewhere else or if x is a constant, since the compiler
	// would have calculated the sum of two numbers itself.
	private static boolean IsUntypedArrayAccess(DBinary binary) {
		if (binary.rhs().type() != NodeType.Constant || ((DConstant) binary.rhs()).value() % 4 != 0)
			return false;
		if (binary.lhs().type() == NodeType.Constant)
			return true;
		for (DUse use : binary.uses()) {
			NodeType type = use.node().type();
			if (use.index() == 0 && (type == NodeType.Load || type == NodeType.Store || type == NodeType.IncDec))
				return true;
		}
		for (DUse use : binary.lhs().uses()) {
			if (use.index() == 0 && use.node().type() == NodeType.ArrayRef)
				return true;
		}
		return false;
	}

	// The address of a row is loaded from the table at the start of the array.
	private static boolean IsUntypedRow(DNode node) throws Exception {
		if (node.type() != NodeType.Load || node.getOperand(0).type() != NodeType.ArrayRef)
			return false;
		// Addresses are never stored, so this is the value of a cell.
		for (DUse use : node.uses()) {
			if (use.node().type() == NodeType.Store && use.index() == 1)
				return false;
		}
		while (node.type() == NodeType.Load || node.type() == NodeType.ArrayRef)
			node = node.getOperand(0);
		return node.type() == NodeType.Constant;
	}

	// Without debug info, a cell is only known to be the address of a row if it was added
	// to its own address. Otherwise this is just the sum of two numbers.
	private static boolean IsUntypedCell(DNode node) throws Exception {
		if (node.type() != NodeType.Load || node.getOperand(0).type() != NodeType.ArrayRef || node.usedAsReference())
			return false;
		while (node.type() == NodeType.Load || node.type() == NodeType.ArrayRef)
			node = node.getOperand(0);
		if (node.type() != NodeType.DeclareLocal)
			return false;
		Variable var = ((DDeclareLocal) node).var();
		return var == null || (var.tag() == null && var.rttiType() == null);
	}

	private static boolean CollapseArrayReferences(NodeBlock block, boolean untyped) throws Exception {
		boolean changed = false;

		for (NodeList.reverse_iterator iter = block.nodes().rbegin(); iter.more(); iter.next()) {
			DNode node = iter.node();

			if (node.type() == NodeType.Store || node.type() == NodeType.Load || node.type() == NodeType.IncDec) {
				if (node.getOperand(0).type() != NodeType.ArrayRef && node.getOperand(0).type() != NodeType.TempName
						&& (IsArray(node.getOperand(0).typeSet())
								|| untyped && (node.getOperand(0).type() == NodeType.Constant
										|| IsUntypedRow(node.getOperand(0))))) {
					DConstant index0 = new DConstant(0);
					DArrayRef aref0 = new DArrayRef(node.getOperand(0), index0, 0);
					block.nodes().insertBefore(node, index0);
					block.nodes().insertBefore(node, aref0);
					node.replaceOperand(0, aref0);
					changed = true;
					continue;
				}
			}

			if (node.type() != NodeType.Binary)
				continue;

			DBinary binary = (DBinary) node;
			if (binary.spop() != SPOpcode.add)
				continue;

			// Adding two floats is never an array index.
			if (IsFloat(binary.lhs().typeSet()) && IsFloat(binary.rhs().typeSet()))
				continue;

			if (binary.lhs().type() == NodeType.LocalRef) {
				assert (true);
			}

			DNode row = null;
			if (IsFirstRow(binary.lhs(), binary.rhs()))
				row = binary.lhs();
			else if (IsFirstRow(binary.rhs(), binary.lhs()))
				row = binary.rhs();
			if (row != null) {
				row.setUsedAsReference();
				node.replaceAllUsesWith(row);
				node.removeFromUseChains();
				block.nodes().remove(iter);
				changed = true;
				continue;
			}

			// Check for an array index.
			DNode abase;
			if (untyped)
				abase = IsUntypedArrayAccess(binary) ? binary.lhs() : null;
			else
				abase = GuessArrayBase(binary.lhs(), binary.rhs());
			if (abase == null)
				continue;
			DNode index = (abase == binary.lhs()) ? binary.rhs() : binary.lhs();

			if (ShouldOperantsBeSwitched(abase, index, binary)) {
				abase = binary.rhs();
				index = binary.lhs();
			}

			if (!untyped && !IsReallyLikelyArrayCompute(binary, abase))
				continue;

			if (IsUntypedCell(abase))
				continue;

			// Don't collapse stuff like
			// array[2] += 5;
			if (abase.type() == NodeType.Load) {
				DLoad load = (DLoad) abase;
				if (load.from().type() == NodeType.ArrayRef && binary.uses().size() == 1
						&& index.type() == NodeType.Constant && binary.uses().get(0).node().type() == NodeType.Store) {
					DStore store = (DStore) binary.uses().get(0).node();
					if (store.rhs() == binary)
						continue;
				}
			}

			// Make sure, we don't collapse more dimensions than the array we're dealing
			// with has.
			int num_dims = 1;
			DNode check = abase;
			while (check.type() == NodeType.Load) {
				DLoad load = (DLoad) check;
				if (load.from().type() != NodeType.ArrayRef)
					break;

				num_dims++;
				DArrayRef ref = (DArrayRef) load.from();
				check = ref.lhs();
			}
			// System.out.printf("Already collapsed dims: %d (%s)%n", num_dims,
			// check.type());
			if (HasEnoughArrayDimensions(check, num_dims))
				continue;

			// Multi-dimensional arrays are indexed like:
			// x[y] => x + x[y]
			//
			// We recognize this and just remove the add, ignoring the
			// underlying representation of the array.
			if (index.type() == NodeType.Load && index.getOperand(0) == abase) {
				node.replaceAllUsesWith(index);
				node.removeFromUseChains();
				block.nodes().remove(iter);
				changed = true;
				continue;
			}

			if (index.type() == NodeType.Constant)
				index.setUsedAsArrayIndex();

			// Otherwise, create a new array reference.
			DArrayRef aref = new DArrayRef(abase, index);
			iter.node().replaceAllUsesWith(aref);
			iter.node().removeFromUseChains();
			block.nodes().remove(iter);
			block.nodes().insertBefore(iter.node(), aref);
			changed = true;
		}

		return changed;
	}

	// Find adds that should really be array references.
	// |untyped| only handles what's left after everything with type information is collapsed.
	public static void CollapseArrayReferences(NodeGraph graph, boolean untyped) throws Exception {
		boolean changed;
		do {
			changed = false;
			for (int i = graph.numBlocks() - 1; i >= 0; i--)
				changed |= CollapseArrayReferences(graph.blocks(i), untyped);
		} while (changed);
	}

	public static boolean HasEnoughArrayDimensions(DNode check, int num_dims) throws Exception {
		switch (check.type()) {
		case Load: {
			return HasEnoughArrayDimensions(((DLoad) check).from(), num_dims);
		}
		case DeclareLocal: {
			DDeclareLocal local = (DDeclareLocal) check;
			// System.out.printf("localvar %s has %d dimensions.%n", local.var().name(),
			// local.var().dims().length);
			if (local.var() != null && local.var().dims() != null && local.var().dims().length < num_dims)
				return true;
			break;
		}
		case Global: {
			DGlobal global = (DGlobal) check;
			// System.out.printf("global %s has %d dimensions.%n", global.var().name(),
			// global.var().dims().length);
			if (global.var() != null && global.var().dims() != null && global.var().dims().length < num_dims)
				return true;
			break;
		}
		case GenArray: {
			DGenArray genarray = (DGenArray) check;
			// System.out.printf("genarray %s has %d dimensions.%n", genarray.var().name(),
			// genarray.var().dims().length);
			if (genarray.var() != null && genarray.var().dims() != null && genarray.var().dims().length < num_dims)
				return true;
			break;
		}
		case Constant: {
			// Hopefully this isn't too blue-eyed. Can't get a variable of a constant..
			// Catches cases like
			// new Float:newspeed = GetEntPropFloat(client, PropType:1, "m_flMaxspeed", 0) +
			// g_flClassApplySpeed[client];
			// DConstant constant = (DConstant)check;
			// System.out.printf("constant = %d.%n", constant.value());
			if (check.uses().size() == 1 && check.uses().get(0).node().type() == NodeType.Binary
					&& check.uses().get(0).node().getOperand(0) != check) {
				return HasEnoughArrayDimensions(check.uses().get(0).node().getOperand(0), num_dims);
			}

			break;
		}
		default:
			break;
		}
		return false;
	}

	public static void CoalesceLoadsAndDeclarations(NodeGraph graph) throws Exception {
		for (int i = 0; i < graph.numBlocks(); i++) {
			NodeBlock block = graph.blocks(i);
			for (NodeList.iterator iter = block.nodes().begin(); iter.more();) {
				DNode node = iter.node();

				if (node.type() == NodeType.DeclareLocal) {
					// Peephole next = store(this, expr)
					DDeclareLocal local = (DDeclareLocal) node;
					if (node.next().type() == NodeType.Store) {
						DStore store = (DStore) node.next();
						if (store.getOperand(0) == local && store.getOperand(1).type() != NodeType.Unary) {
							DNode replacement;
							if (store.spop() != SPOpcode.nop)
								replacement = new DBinary(store.spop(), local.getOperand(0), store.getOperand(1));
							else
								replacement = store.getOperand(1);
							local.replaceOperand(0, replacement);
							store.removeFromUseChains();
							iter.next();
							block.nodes().remove(iter);
							continue;
						}
					}
				}

				iter.next();
			}
		}
	}

	private static void CoalesceLoadStores(NodeBlock block) throws Exception {
		for (NodeList.reverse_iterator riter = block.nodes().rbegin(); riter.more(); riter.next()) {
			if (riter.node().type() != NodeType.Store)
				continue;

			DStore store = (DStore) riter.node();

			DNode coalesce = null;
			if (store.rhs().type() == NodeType.Binary) {
				DBinary rhs = (DBinary) store.rhs();
				// If the result is used elsewhere too, it would be calculated again there
				// using the already changed variable.
				if (rhs.lhs().type() == NodeType.Load && rhs.uses().size() == 1) {
					DLoad load = (DLoad) rhs.lhs();
					if (load.from() == store.lhs()) {
						coalesce = rhs.rhs();
					} else if (load.from().type() == NodeType.ArrayRef && store.lhs().type() == NodeType.Load) {
						DArrayRef aref = (DArrayRef) load.from();
						load = (DLoad) store.lhs();
						if (aref.abase() == load && aref.index().type() == NodeType.Constant
								&& ((DConstant) aref.index()).value() == 0) {
							coalesce = rhs.rhs();
							store.replaceOperand(0, aref);
						}
					}
				}
				if (coalesce != null)
					store.makeStoreOp(rhs.spop());
			} else if (store.rhs().type() == NodeType.Load && store.rhs().getOperand(0) == store.lhs()) {
				// AWFUL PATTERN MATCHING AHEAD.
				// This *looks* like a dead store, but there is probably
				// something in between the load and store that changes
				// the reference. We assume this has to be an incdec.
				if (store.prev().type() == NodeType.IncDec && store.prev().getOperand(0) == store.rhs()) {
					// This detects a weird case in ucp.smx:
					// v0 = ArrayRef
					// v1 = Load(v0)
					// -- Dec(v1)
					// -- Store(v0, v1)
					// This appears to be:
					// *ref = (--*ref)
					// But, this should suffice:
					// --*ref
					store.removeFromUseChains();
					block.nodes().remove(riter);
					assert (riter.node().type() == NodeType.IncDec);
					riter.node().replaceOperand(0, riter.node().getOperand(0).getOperand(0));
				}
			}

			if (coalesce != null)
				store.replaceOperand(1, coalesce);
		}
	}

	public static void CoalesceLoadStores(NodeGraph graph) throws Exception {
		for (int i = 0; i < graph.numBlocks(); i++)
			CoalesceLoadStores(graph.blocks(i));
	}

	private static Signature SignatureOf(DNode node) {
		if (node.type() == NodeType.Call)
			return ((DCall) node).function();
		return ((DSysReq) node).nativeX();
	}

	// Print the initialization of strings
	// new String:bla[] = "HALLO";
	// Print local inline arrays too!
	// new x[] = {1,2,3};
	// Print static copys of arrays
	// arr1 = arr2;
	private static TypeUnit ArrayTypeOf(DNode array) {
		if (array.typeSet().numTypes() == 0)
			return null;
		TypeUnit tu = array.typeSet().types(0);
		if (tu.kind() == TypeUnit.Kind.Reference)
			tu = tu.inner();
		return tu.kind() == TypeUnit.Kind.Array ? tu : null;
	}

	private static DGlobal LookupArray(PawnFile file, DConstant address) {
		Variable var = file.lookupGlobal(address.value());
		if (var == null)
			var = file.lookupVariable(address.pc(), address.value(), Scope.Static);
		if (var == null)
			return null;
		DGlobal global = new DGlobal(var);
		global.addType(TypeUnit.FromVariable(var));
		return global;
	}

	// Does this literal look like a string that's exactly as long as the copied data?
	private static boolean IsText(PawnFile file, long address, long bytes) {
		String text = file.stringFromData(address);
		int charSize = file instanceof AMXModXFile ? 4 : 1;
		long size = (text.getBytes(StandardCharsets.UTF_8).length + 1) * charSize;
		if ((size + 3) / 4 * 4 != bytes)
			return false;
		return text.matches("[ -~\\x80-\\ufffc]*") || text.matches("[\\x01-\\x04\t\r\n -~\\x80-\\ufffc]{4,}");
	}

	// The compiler creates a new copy of a literal each time, so only variables are used repeatedly.
	private static boolean IsUsedOnce(PawnFile file, long address) {
		byte[] code = file.code().bytes();
		int uses = 0;
		for (int i = 0; i + 4 <= code.length; i += 4) {
			if (BitConverter.ToInt32(code, i) == address)
				uses++;
		}
		return uses <= 1;
	}

	private static DNode CopiedArray(PawnFile file, DConstant address, long bytes, TypeUnit type) {
		DGlobal global = LookupArray(file, address);
		if (global != null)
			return global;

		DInlineArray ia = new DInlineArray(address.value(), bytes);
		if ((type == null || type.type().type() == CellType.None) && IsText(file, address.value(), bytes))
			ia.addType(new TypeUnit(new PawnType(CellType.Character), 1));
		else if (type != null)
			ia.addType(type);
		else if (!IsUsedOnce(file, address.value()))
			return new DGlobal(file.unnamedArray(address.value()));
		return ia;
	}

	private static boolean IsFirstUse(DDeclareLocal local, DNode user) throws Exception {
		for (DNode node = user.prev(); node.type() != NodeType.Sentinel; node = node.prev()) {
			if (node == local)
				return true;
			for (int i = 0; i < node.numOperands(); i++) {
				if (node.getOperand(i) == local)
					return false;
			}
		}
		return false;
	}

	// Print array copies as assignments.
	public static void HandleMemCopys(NodeGraph graph) throws Exception {
		PawnFile file = graph.file();
		for (int i = 0; i < graph.numBlocks(); i++) {
			NodeBlock block = graph.blocks(i);
			for (NodeList.iterator iter = block.nodes().begin(); iter.more();) {
				DNode node = iter.node();
				iter.next();
				// Arrays passed to a call are handled in |AnalyzeHeapNode|.
				if (node.type() != NodeType.MemCopy || node.getOperand(0).type() == NodeType.Heap)
					continue;

				DMemCopy copy = (DMemCopy) node;
				DNode to = copy.to();
				DNode from = copy.from();
				if (to.type() == NodeType.Constant) {
					DGlobal global = LookupArray(file, (DConstant) to);
					to = global != null ? global : new DGlobal(file.unnamedArray(((DConstant) to).value()));
				}
				if (from.type() == NodeType.Constant)
					from = CopiedArray(file, (DConstant) from, copy.bytes(), ArrayTypeOf(to));

				DNode last = block.nodes().last();
				boolean isReturned = graph.function().isStringReturn() && last.type() == NodeType.Return
						&& last.getOperand(0) == copy.from();
				copy.removeFromUseChains();
				if (isReturned) {
					// |return str;| copies the string to a hidden argument.
					last.replaceOperand(0, from);
					block.nodes().remove(copy);
				} else if (from.type() == NodeType.InlineArray && to.type() == NodeType.DeclareLocal
						&& IsFirstUse((DDeclareLocal) to, copy)) {
					// This is the initialization of the array.
					to.replaceOperand(0, from);
					block.nodes().remove(copy);
				} else {
					block.replace(copy, new DStore(to, from));
				}
			}
		}
	}

	private static boolean AnalyzeHeapNode(NodeBlock block, DHeap node) throws Exception {
		// Easy case: compiler needed a lvalue.
		if (node.uses().size() == 2) {
			DUse lastUse = node.uses().getLast();
			DUse firstUse = node.uses().getFirst();
			if ((lastUse.node().type() == NodeType.Call || lastUse.node().type() == NodeType.SysReq)
					&& firstUse.node().type() == NodeType.Store && firstUse.index() == 0) {
				lastUse.node().replaceOperand(lastUse.index(), firstUse.node().getOperand(1));
				return true;
			}

			if ((lastUse.node().type() == NodeType.Call || lastUse.node().type() == NodeType.SysReq)
					&& firstUse.node().type() == NodeType.MemCopy && firstUse.index() == 0) {
				// heap -> memcpy always reads from DAT + constant
				DMemCopy memcopy = (DMemCopy) firstUse.node();
				DConstant cv = (DConstant) memcopy.from();
				DInlineArray ia = new DInlineArray(cv.value(), memcopy.bytes());
				block.nodes().insertAfter(node, ia);
				lastUse.node().replaceOperand(lastUse.index(), ia);

				// Give the inline array some type information.
				Signature signature = SignatureOf(lastUse.node());
				if (signature.args() != null) {
					TypeUnit tu = TypeUnit.FromArgument(signature.args()[lastUse.index()]);
					ia.addType(tu);
				}
				return true;
			}

			// Ternary operator with functions returning arrays.
			if (lastUse.node().type() == NodeType.Store && firstUse.node().type() == NodeType.Phi
					&& firstUse.node().numOperands() == 2 && node.next().type() == NodeType.Call) {
				lastUse.node().replaceOperand(lastUse.index(), node.next());
				return true;
			}
		} else if (node.uses().size() == 1) {
			// A function returning a string.
			DUse use = node.uses().getLast();
			if (use.node().type() == NodeType.SysReq || use.node().type() == NodeType.Call) {
				// Find the corresponding call. This is a hugh hack, but i can't think of
				// anything better now.
				DNode next = node;
				while (next != use.node()) {
					if (next.type() == NodeType.Call)
						break;
					next = next.next();
				}

				if (next.type() == NodeType.Call) {
					DCall call = (DCall) next;
					if (call.function().isStringReturn()) {
						use.node().replaceOperand(use.index(), call);
						return true;
					}
				}
			}
		}

		return false;
	}

	private static void AnalyzeHeapUsage(NodeBlock block) throws Exception {
		for (NodeList.reverse_iterator riter = block.nodes().rbegin(); riter.more(); riter.next()) {
			if (riter.node().type() == NodeType.Heap) {
				if (AnalyzeHeapNode(block, (DHeap) riter.node()))
					block.nodes().remove(riter);
			}
		}
	}

	public static void AnalyzeHeapUsage(NodeGraph graph) throws Exception {
		for (int i = 0; i < graph.numBlocks(); i++)
			AnalyzeHeapUsage(graph.blocks(i));
	}

	public static String PrintRecursively(DNode node, DNode start) {
		String ret = node.type().toString() + "#" + node.hashCode() + " (uses: " + node.uses().size() + ")\n";
		switch (node.type()) {
		case Binary: {
			DBinary binary = (DBinary) node;
			DNode abase = GuessArrayBase(binary.lhs(), binary.rhs());
			ret += "\tbase: "
					+ (abase == null ? "null"
							: abase.type().toString() + "#" + abase.hashCode() + " (uses: " + abase.uses().size() + ")")
					+ "\n";
			ret += "\tislikelyarray: " + (abase == null ? "false" : IsReallyLikelyArrayCompute(binary, abase)) + "\n";
			ret += "\tlhs: " + binary.lhs().type().toString() + "#" + binary.lhs().hashCode() + " (uses: "
					+ binary.lhs().uses().size() + ")\n";
			ret += "\top: " + binary.spop().toString() + "\n";
			ret += "\trhs: " + binary.rhs().type().toString() + "#" + binary.rhs().hashCode() + " (uses: "
					+ binary.rhs().uses().size() + ")\n";
			break;
		}
		case Constant: {
			DConstant constant = (DConstant) node;
			ret += "\tval: " + constant.value() + "\n";
			break;
		}
		case Load: {
			DLoad load = (DLoad) node;
			ret += "\tfrom: " + load.from().type().toString() + "#" + load.from().hashCode() + " (uses: "
					+ load.from().uses().size() + ")\n";
			break;
		}
		case Store: {
			DStore store = (DStore) node;
			ret += "\tlhs: " + store.lhs().type().toString() + "#" + store.lhs().hashCode() + " (uses: "
					+ store.lhs().uses().size() + ")\n";
			ret += "\top: " + store.spop().toString() + "\n";
			ret += "\trhs: " + store.rhs().type().toString() + "#" + store.rhs().hashCode() + " (uses: "
					+ store.rhs().uses().size() + ")\n";
			break;
		}
		case ArrayRef: {
			DArrayRef arrayref = (DArrayRef) node;
			ret += "\tlhs: " + arrayref.lhs().type().toString() + "#" + arrayref.lhs().hashCode() + " (uses: "
					+ arrayref.lhs().uses().size() + ")\n";
			ret += "\trhs: " + arrayref.rhs().type().toString() + "#" + arrayref.rhs().hashCode() + " (uses: "
					+ arrayref.rhs().uses().size() + ")\n";
			break;
		}
		case DeclareLocal: {
			DDeclareLocal local = (DDeclareLocal) node;
			ret += "\tvar: " + (local.var() != null ? local.var().name() : "") + "\n";
			ret += "\tvalue: "
					+ (local.value() != null
							? local.value().type().toString() + "#" + local.value().hashCode() + " (uses: "
									+ local.value().uses().size() + ")"
							: "")
					+ "\n";
			break;
		}
		default:
			break;
		}
		ret += "\n";
		if (node.prev() != start)
			return ret + PrintRecursively(node.prev(), start);
		else
			return ret;
	}
}
