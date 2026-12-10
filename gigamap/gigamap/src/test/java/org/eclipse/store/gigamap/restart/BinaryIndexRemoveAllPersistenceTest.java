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

import org.eclipse.store.gigamap.types.BinaryCompositeIndexer;
import org.eclipse.store.gigamap.types.BinaryIndexerLong;
import org.eclipse.store.gigamap.types.CompositeIndexer;
import org.eclipse.store.gigamap.types.GigaMap;
import org.eclipse.store.gigamap.types.HashingCompositeIndexer;
import org.eclipse.store.storage.embedded.types.EmbeddedStorage;
import org.eclipse.store.storage.embedded.types.EmbeddedStorageManager;

import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@code removeAll()} followed by a store must leave an empty index after a restart. Because {@code removeAll()}
 * resets the entity ids, stale bits would match the next entities and corrupt query results.
 */
public class BinaryIndexRemoveAllPersistenceTest
{
	static final class Rec
	{
		final long a;

		Rec(final long a)
		{
			this.a = a;
		}
	}

	static final class AIndexer extends BinaryIndexerLong.Abstract<Rec>
	{
		@Override
		public String name()
		{
			return "a";
		}

		@Override
		protected Long getLong(final Rec entity)
		{
			return entity.a;
		}
	}

	static final class BinaryComposite extends BinaryCompositeIndexer.Abstract<Rec>
	{
		@Override
		public String name()
		{
			return "composite";
		}

		@Override
		public long[] index(final Rec entity, final long[] carrier)
		{
			final long[] result = carrier != null && carrier.length >= 2 ? carrier : new long[2];
			result[0] = entity.a;
			result[1] = 7;
			return result;
		}
	}

	static final class HashingComposite extends HashingCompositeIndexer.Abstract<Rec>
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
			result[1] = 7L;
			return result;
		}
	}

	@Test
	void binaryIndex_removeAll_noStaleBitsAfterRestart(@TempDir final Path dir)
	{
		final AIndexer a = new AIndexer();

		final GigaMap<Rec> map = GigaMap.New();
		map.index().bitmap().ensure(a);
		try(final EmbeddedStorageManager storage = EmbeddedStorage.start(map, dir))
		{
			for(int i = 0; i < 10; i++)
			{
				map.add(new Rec(i));
			}
			map.store();

			map.removeAll();
			map.store();
		}

		final GigaMap<Rec> loaded = GigaMap.New();
		try(final EmbeddedStorageManager storage = EmbeddedStorage.start(loaded, dir))
		{
			assertEquals(0, loaded.size());

			// the new entities get the ids 0..9 again, all with value 1
			for(int i = 0; i < 10; i++)
			{
				loaded.add(new Rec(1));
			}
			assertEquals(0, loaded.query(a.is(5L)).count(), "stale bits of removed entities match new entities");
			assertEquals(10, loaded.query(a.is(1L)).count());
		}
	}

	@Test
	void binaryComposite_removeAll_indexIsEmptyAfterRestart(@TempDir final Path dir)
	{
		compositeRemoveAll_indexIsEmptyAfterRestart(dir, new BinaryComposite());
	}

	@Test
	void hashingComposite_removeAll_indexIsEmptyAfterRestart(@TempDir final Path dir)
	{
		compositeRemoveAll_indexIsEmptyAfterRestart(dir, new HashingComposite());
	}

	private static void compositeRemoveAll_indexIsEmptyAfterRestart(
		final Path                     dir      ,
		final CompositeIndexer<Rec, ?> composite
	)
	{
		final GigaMap<Rec> map = GigaMap.New();
		map.index().bitmap().ensure(composite);
		try(final EmbeddedStorageManager storage = EmbeddedStorage.start(map, dir))
		{
			for(int i = 0; i < 100; i++)
			{
				map.add(new Rec(i % 10));
			}
			map.store();

			map.removeAll();
			map.store();
			assertEquals(0, dataSize(map));
		}

		final GigaMap<Rec> loaded = GigaMap.New();
		try(final EmbeddedStorageManager storage = EmbeddedStorage.start(loaded, dir))
		{
			assertEquals(0, loaded.size());
			assertEquals(0, dataSize(loaded), "persisted index still holds the removed entities");
		}
	}

	private static int dataSize(final GigaMap<Rec> map)
	{
		return map.index().bitmap().createStatistics().entries().get("composite").totalDataMemorySize();
	}
}
