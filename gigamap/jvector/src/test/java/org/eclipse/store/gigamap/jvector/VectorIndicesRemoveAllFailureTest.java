package org.eclipse.store.gigamap.jvector;

/*-
 * #%L
 * EclipseStore GigaMap JVector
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

import org.eclipse.store.gigamap.types.GigaMap;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link GigaMap#removeAll()} when a vector index fails to clear: every other vector index of the group is
 * cleared, the first failure is thrown with later ones suppressed, the group is marked for the next store, the ids
 * of the removed entities are not reused, and {@link GigaMap#reindex()} repairs the failed index.
 */
class VectorIndicesRemoveAllFailureTest
{
    static final int COUNT = 5;

    record Document(int no) {}

    static final class InjectedError extends Error
    {
        InjectedError(final String message)
        {
            super(message);
        }
    }

    static float[] position(final int no)
    {
        return new float[]{1.0f + no, 1.0f + no % 3, no * 0.5f};
    }

    static class DocumentVectorizer extends Vectorizer<Document>
    {
        @Override
        public float[] vectorize(final Document entity)
        {
            return position(entity.no());
        }
    }

    private static VectorIndexConfiguration config()
    {
        return VectorIndexConfiguration.builder()
            .dimension(3)
            .similarityFunction(VectorSimilarityFunction.EUCLIDEAN)
            .build();
    }

    private static Set<Long> entityIds(final VectorIndex<Document> index)
    {
        final Set<Long> ids = new TreeSet<>();
        index.search(position(0), COUNT * 4).toList().forEach(entry -> ids.add(entry.entityId()));
        return ids;
    }

    private static IllegalStateException failure(final String name)
    {
        return new IllegalStateException("removeAll failure in " + name);
    }

    /**
     * Replaces the named index in the group's table by a proxy whose internalRemoveAll() throws the supplied
     * failure, and returns the original, which every other call reaches. A proxy cannot be stored, so the original
     * must be restored before the map is stored.
     */
    @SuppressWarnings("unchecked")
    private static VectorIndex.Internal<Document> failRemoveAll(
        final VectorIndices<Document> indices,
        final String                  name   ,
        final Supplier<Throwable>     failure
    )
    {
        final VectorIndices.Default<Document> group   = (VectorIndices.Default<Document>)indices;
        final VectorIndex.Internal<Document>  real    = group.vectorIndices.get(name);
        final VectorIndex.Internal<Document>  failing = (VectorIndex.Internal<Document>)Proxy.newProxyInstance(
            VectorIndex.Internal.class.getClassLoader(),
            new Class<?>[]{VectorIndex.Internal.class},
            (proxy, method, args) ->
            {
                if("internalRemoveAll".equals(method.getName()) && method.getParameterCount() == 0)
                {
                    throw failure.get();
                }
                try
                {
                    return method.invoke(real, args);
                }
                catch(final InvocationTargetException e)
                {
                    throw e.getCause();
                }
            }
        );
        group.vectorIndices.put(name, failing);
        return real;
    }

    private static void restore(
        final VectorIndices<Document>        indices,
        final String                         name   ,
        final VectorIndex.Internal<Document> real
    )
    {
        ((VectorIndices.Default<Document>)indices).vectorIndices.put(name, real);
    }

    // The state-change flag decides whether the next store writes the group; it has no public accessor.
    private static boolean childrenMarked(final VectorIndices<Document> indices) throws ReflectiveOperationException
    {
        final Method stateChangedChildren = Class.forName("org.eclipse.store.gigamap.types.AbstractStateChangeFlagged")
            .getDeclaredMethod("stateChangedChildren");
        stateChangedChildren.setAccessible(true);
        return (Boolean)stateChangedChildren.invoke(indices);
    }

    private static GigaMap<Document> populatedMap()
    {
        final GigaMap<Document> gigaMap = GigaMap.New();
        for(int i = 0; i < COUNT; i++)
        {
            gigaMap.add(new Document(i));
        }
        return gigaMap;
    }

    @Test
    void aFailingVectorIndexDoesNotKeepTheOthersFromBeingCleared()
    {
        final GigaMap<Document>       gigaMap = populatedMap();
        final VectorIndices<Document> indices = gigaMap.index().register(VectorIndices.Category());
        final VectorIndex<Document>   first   = indices.add("first" , config(), new DocumentVectorizer());
        final VectorIndex<Document>   second  = indices.add("second", config(), new DocumentVectorizer());
        final VectorIndex<Document>   third   = indices.add("third" , config(), new DocumentVectorizer());
        failRemoveAll(indices, "first" , () -> failure("first" ));
        failRemoveAll(indices, "second", () -> failure("second"));

        final IllegalStateException failure = assertThrows(IllegalStateException.class, gigaMap::removeAll);

        assertEquals("removeAll failure in first", failure.getMessage());
        assertEquals(1, failure.getSuppressed().length);
        assertEquals("removeAll failure in second", failure.getSuppressed()[0].getMessage());
        assertEquals(0, gigaMap.size());
        assertEquals(Set.of(), entityIds(third), "the index after the failing ones must be cleared");
        assertEquals(COUNT, entityIds(first).size(), "precondition: the failing index did not clear");
        assertEquals(COUNT, entityIds(second).size(), "precondition: the failing index did not clear");
    }

    @Test
    void theSameFailureFromTwoIndicesIsThrownOnce()
    {
        final GigaMap<Document>       gigaMap = populatedMap();
        final VectorIndices<Document> indices = gigaMap.index().register(VectorIndices.Category());
        indices.add("first" , config(), new DocumentVectorizer());
        indices.add("second", config(), new DocumentVectorizer());
        final VectorIndex<Document>   third   = indices.add("third", config(), new DocumentVectorizer());
        final IllegalStateException   shared  = failure("shared");
        failRemoveAll(indices, "first" , () -> shared);
        failRemoveAll(indices, "second", () -> shared);

        final IllegalStateException failure = assertThrows(IllegalStateException.class, gigaMap::removeAll);

        assertSame(shared, failure);
        assertEquals(0, failure.getSuppressed().length, "a failure must not be added to itself");
        assertEquals(Set.of(), entityIds(third), "the index after them must be cleared");
    }

    @Test
    void theGroupIsMarkedForTheNextStoreDespiteTheFailure() throws ReflectiveOperationException
    {
        final GigaMap<Document>       gigaMap = populatedMap();
        final VectorIndices<Document> indices = gigaMap.index().register(VectorIndices.Category());
        indices.add("failed" , config(), new DocumentVectorizer());
        indices.add("cleared", config(), new DocumentVectorizer());
        failRemoveAll(indices, "failed", () -> failure("failed"));
        ((VectorIndices.Internal<Document>)indices).clearStateChangeMarkers();
        assertFalse(childrenMarked(indices), "precondition: no pending change");

        assertThrows(IllegalStateException.class, gigaMap::removeAll);

        assertTrue(childrenMarked(indices), "the cleared index must be stored by the next store");
    }

    @Test
    void anErrorStopsTheClearingAndKeepsTheEarlierFailure()
    {
        final GigaMap<Document>       gigaMap = populatedMap();
        final VectorIndices<Document> indices = gigaMap.index().register(VectorIndices.Category());
        final VectorIndex<Document>   cleared = indices.add("cleared", config(), new DocumentVectorizer());
        indices.add("failed", config(), new DocumentVectorizer());
        indices.add("error" , config(), new DocumentVectorizer());
        final VectorIndex<Document>   last    = indices.add("last", config(), new DocumentVectorizer());
        failRemoveAll(indices, "failed", () -> failure("failed"));
        failRemoveAll(indices, "error" , () -> new InjectedError("removeAll error in error"));

        final InjectedError error = assertThrows(InjectedError.class, gigaMap::removeAll);

        assertEquals(1, error.getSuppressed().length);
        assertEquals("removeAll failure in failed", error.getSuppressed()[0].getMessage());
        assertEquals(Set.of(), entityIds(cleared), "the index before the Error must be cleared");
        assertEquals(COUNT, entityIds(last).size(), "an Error stops the clearing");
        assertEquals(COUNT, gigaMap.add(new Document(100)), "no id of a removed entity is reused after an Error");
    }

    @Test
    void theStaleEntriesFindNoEntityAndReindexRemovesThem()
    {
        final GigaMap<Document>       gigaMap = populatedMap();
        final VectorIndices<Document> indices = gigaMap.index().register(VectorIndices.Category());
        final VectorIndex<Document>   failed  = indices.add("failed" , config(), new DocumentVectorizer());
        final VectorIndex<Document>   cleared = indices.add("cleared", config(), new DocumentVectorizer());
        final VectorIndex.Internal<Document> real = failRemoveAll(indices, "failed", () -> failure("failed"));
        assertThrows(IllegalStateException.class, gigaMap::removeAll);
        restore(indices, "failed", real);

        final long entityId = gigaMap.add(new Document(100));

        assertEquals(COUNT, entityId, "no id of a removed entity is reused after a failed removeAll");
        assertEquals(COUNT + 1, entityIds(failed).size(), "precondition: the failed index keeps the stale entries");
        failed.search(position(0), COUNT * 4).toList().forEach(entry ->
        {
            if(entry.entityId() != entityId)
            {
                assertNull(entry.entity(), "a stale entry must find no entity");
            }
        });
        assertEquals(Set.of(entityId), entityIds(cleared));

        gigaMap.reindex();

        assertEquals(Set.of(entityId), entityIds(failed), "reindex() must remove the stale entries");
        assertEquals(Set.of(entityId), entityIds(cleared));
    }
}
