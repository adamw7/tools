package io.github.adamw7.tools.data.uniqueness;

import java.util.Arrays;
import java.util.Set;

import io.github.adamw7.tools.data.structure.OpenAddressingSet;

/**
 * Remembers the key of every row it is shown and reports the first one seen twice.
 * What it remembers grows with the data, so each row's key is kept as small as it can
 * be: in an {@link OpenAddressingSet}, which holds its elements in flat arrays rather
 * than in a node per element, and, for a key of a single column, as the cell itself
 * rather than as a {@link Key} wrapping a one-element array.
 */
public class KeyFinder {

	/**
	 * Stands in for a {@code null} cell of a single-column key, since the set cannot hold
	 * {@code null}. A {@link Key} needs none: it holds a {@code null} cell as it is.
	 */
	private static final Object NULL_CELL = new Object();

	private final int[] indices;
	private final int expectedColumns;
	private final Set<Object> seen = new OpenAddressingSet<>();
	private long rowNumber = 0;

	public KeyFinder(int[] indices) {
		this.indices = indices;
		this.expectedColumns = Arrays.stream(indices).max().orElse(-1) + 1;
	}

	public boolean found(String[] row) {
		if (row == null) {
			return false;
		}
		++rowNumber;
		checkArity(row);
		return !seen.add(compactKey(row));
	}

	protected Key key(String[] row) {
		checkArity(row);
		return project(row);
	}

	/**
	 * The row's key in the form it is remembered in. A single column is the cell itself:
	 * every element of the set is then a cell, so a cell can never be mistaken for a
	 * {@link Key}, and a row costs the set two references and nothing it allocates.
	 */
	private Object compactKey(String[] row) {
		if (indices.length == 1) {
			String cell = row[indices[0]];
			return cell == null ? NULL_CELL : cell;
		}
		return project(row);
	}

	private Key project(String[] row) {
		String[] values = new String[indices.length];
		for (int i = 0; i < indices.length; ++i) {
			values[i] = row[indices[i]];
		}
		return new Key(values);
	}

	/**
	 * Refuses a row too short for the key before projecting it. The indices come from the
	 * header, so a row that arrives with fewer columns than the file declares — a CSV line
	 * with a delimiter missing — is data the caller has to fix, and it is reported as such
	 * instead of reaching them as an {@code ArrayIndexOutOfBoundsException} naming nothing.
	 */
	private void checkArity(String[] row) {
		if (row.length < expectedColumns) {
			throw new RaggedRowException(rowNumber, expectedColumns, row.length, row);
		}
	}
}
