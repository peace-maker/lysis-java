package lysis.builder.structure;

import java.util.LinkedList;

import lysis.nodes.NodeBlock;
import lysis.nodes.types.DNode;

public class LogicChain {
	public class Node {
		private NodeBlock source_;
		private DNode expression_;
		private LogicChain subChain_;
		private boolean negated_;

		public Node(NodeBlock source, DNode expression, boolean negated) {
			source_ = source;
			expression_ = expression;
			negated_ = negated;
		}

		public Node(LogicChain subChain, boolean negated) {
			subChain_ = subChain;
			negated_ = negated;
		}

		// The block whose statements are part of this expression, if any.
		public NodeBlock source() {
			return source_;
		}

		public DNode expression() {
			assert (!isSubChain());
			return expression_;
		}

		public boolean isSubChain() {
			return subChain_ != null;
		}

		public LogicChain subChain() {
			return subChain_;
		}

		public boolean negated() {
			return negated_;
		}
	}

	private LogicOperator op_;
	private LinkedList<Node> nodes_ = new LinkedList<Node>();

	public LogicChain(LogicOperator op) {
		op_ = op;
	}

	public void append(NodeBlock source, DNode expression, boolean negated) {
		nodes_.add(new Node(source, expression, negated));
	}

	public void append(LogicChain subChain, boolean negated) {
		nodes_.add(new Node(subChain, negated));
	}

	public LogicOperator op() {
		return op_;
	}

	public LinkedList<Node> nodes() {
		return nodes_;
	}
}
