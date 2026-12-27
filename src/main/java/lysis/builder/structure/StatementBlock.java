package lysis.builder.structure;

import lysis.nodes.NodeBlock;

public class StatementBlock extends ControlBlock {
	ControlBlock next_;
	String exit_;

	public StatementBlock(NodeBlock source, ControlBlock next, String exit) {
		super(source);
		next_ = next;
		exit_ = exit;
	}

	public StatementBlock(NodeBlock source, ControlBlock next) {
		this(source, next, null);
	}

	@Override
	public ControlType type() {
		return ControlType.Statement;
	}

	public ControlBlock next() {
		return next_;
	}

	// |continue| or |break|, if the block ends with one.
	public String exit() {
		return exit_;
	}
}
