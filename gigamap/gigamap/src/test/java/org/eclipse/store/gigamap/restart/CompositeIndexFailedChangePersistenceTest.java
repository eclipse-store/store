package org.eclipse.store.gigamap.restart;

/*-
 * #%L
 * EclipseStore GigaMap
 * %%
 * Copyright (C) 2023 - 2026 MicroStream Software
 * %%
 * This program and the accompanying materials are made
 * available under the terms of the Eclipse Public License 2.0
 * which is available at https://www.eclipse.org/legal/epl-2.0/
 * 
 * SPDX-License-Identifier: EPL-2.0
 * #L%
 */

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.eclipse.store.gigamap.types.GigaMap;
import org.eclipse.store.gigamap.types.HashingCompositeIndexer;
import org.eclipse.store.storage.embedded.types.EmbeddedStorage;
import org.eclipse.store.storage.embedded.types.EmbeddedStorageManager;

import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A composite key change that fails in a later sub index must still flag the composite, so that the sub indices
 * changed before the failing one are written by the next store.
 */
public class CompositeIndexFailedChangePersistenceTest
{
	static final class Rec
	{
		long   a;
		Object b;

		Rec(final long a, final Object b)
		{
			this.a = a;
			this.b = b;
		}
	}

	// a key component whose hashing fails, as user key code may do
	static final class FailingHashKey
	{
		@Override
		public int hashCode()
		{
			throw new IllegalStateException("hashCode fails");
		}
	}

	static final class Composite extends HashingCompositeIndexer.Abstract<Rec>
	{
		@Override
		public String name()
		{
			return "composite";
		}

		@Override
		public Object[] index(final Rec entity, final Object[] carrier)
		{
			final Object[] result = carrier != null && carrier.length >= 2 ? carrier : new Object[2];
			result[0] = entity.a;
			result[1] = entity.b;
			return result;
		}
	}

	@Test
	void subIndexChangedBeforeAFailingOneIsPersisted(@TempDir final Path dir)
	{
		final Composite composite = new Composite();
		final Object[]  oldKey    = new Object[]{0L, "x"};
		final long      oldKeyCountBeforeRestart;

		final GigaMap<Rec> map = GigaMap.New();
		map.index().bitmap().ensure(composite);
		try(final EmbeddedStorageManager storage = EmbeddedStorage.start(map, dir))
		{
			final Rec first = new Rec(0, "x");
			map.add(first);
			for(int i = 1; i < 10; i++)
			{
				map.add(new Rec(i, "x"));
			}
			map.store();

			// sub index 0 (a: 0 -> 100) changes, then sub index 1 (b: "x" -> failing key) throws
			assertThrows(IllegalStateException.class, () -> map.update(first, r ->
			{
				r.a = 100;
				r.b = new FailingHashKey();
			}));
			assertEquals(10, map.size(), "a failure that is not a constraint violation keeps the entity");
			map.store();
			oldKeyCountBeforeRestart = map.query(composite.is(oldKey)).count();
			assertEquals(0, oldKeyCountBeforeRestart, "sub index 0 moved the entity away from the old key");
		}

		final GigaMap<Rec> loaded = GigaMap.New();
		try(final EmbeddedStorageManager storage = EmbeddedStorage.start(loaded, dir))
		{
			assertEquals(10, loaded.size());
			assertEquals(
				oldKeyCountBeforeRestart,
				loaded.query(composite.is(oldKey)).count(),
				"persisted index differs from the stored one"
			);
		}
	}
}
