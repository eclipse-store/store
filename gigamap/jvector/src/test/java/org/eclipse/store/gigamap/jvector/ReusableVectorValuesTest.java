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

import io.github.jbellis.jvector.graph.RandomAccessVectorValues;
import io.github.jbellis.jvector.graph.similarity.BuildScoreProvider;
import io.github.jbellis.jvector.graph.similarity.DefaultSearchScoreProvider;
import io.github.jbellis.jvector.vector.VectorSimilarityFunction;
import io.github.jbellis.jvector.vector.MemorySegmentVectorProvider;
import io.github.jbellis.jvector.vector.VectorizationProvider;
import io.github.jbellis.jvector.vector.types.VectorFloat;
import io.github.jbellis.jvector.vector.types.VectorTypeSupport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class ReusableVectorValuesTest
{
    private static final VectorTypeSupport TYPES = VectorizationProvider.getInstance().getVectorTypeSupport();

    @TempDir
    Path directory;

    private VectorFile open()
    {
        final VectorFile file = VectorFile.Default.open(this.directory, "vectors", 2, 256L, 0L, 0L, "test");
        file.recovered();
        file.write(0, new float[]{1f, 0f}, Vectorizer.NO_KEY);
        file.write(1, new float[]{0f, 1f}, Vectorizer.NO_KEY);
        return file;
    }

    private RandomAccessVectorValues values(final MappedVectorValues mapped)
    {
        return new ReusableVectorValues(new NullSafeVectorValues(mapped, 2, TYPES), TYPES);
    }

    @Test
    void reusesTheDestinationWithoutCallingTheAllocatingRead()
    {
        try(final VectorFile file = this.open())
        {
            final MappedVectorValues mapped = new MappedVectorValues(file, TYPES)
            {
                @Override
                public VectorFloat<?> getVector(final int ordinal)
                {
                    fail("present vectors must be copied directly into the reusable destination");
                    return null;
                }
            };
            final RandomAccessVectorValues values = this.values(mapped);
            final VectorFloat<?> first = values.getVector(0);
            assertEquals(1f, first.get(0));
            assertSame(first, values.getVector(1));
            assertEquals(0f, first.get(0));
            assertEquals(1f, first.get(1));
            assertTrue(values.isValueShared());
            assertNotSame(first, values.copy().getVector(0));
            assertArrayEquals(new float[]{1f, 0f}, file.read(0));
        }
    }

    @Test
    void exactSearchConsumesEachCandidateBeforeTheNextReadIncludingHoles()
    {
        try(final VectorFile file = this.open())
        {
            final var mapped = new MappedVectorValues(file, TYPES)
            {
                @Override
                public VectorFloat<?> getVector(final int ordinal)
                {
                    throw new AssertionError("unexpected allocating read of ordinal " + ordinal);
                }
            };
            final var scratch = this.values(mapped);
            final var cached  = new NullSafeVectorValues(new MappedVectorValues.Caching(file, TYPES, 4), 2, TYPES);
            final var query   = TYPES.createFloatVector(new float[]{-2f, 3f});
            for(final var similarity : VectorSimilarityFunction.values())
            {
                final var expected = DefaultSearchScoreProvider.exact(query, similarity, cached).exactScoreFunction();
                final var actual   = DefaultSearchScoreProvider.exact(query, similarity, scratch).exactScoreFunction();
                for(final int ordinal : new int[]{0, 1, 2, 1, 0, 2})
                {
                    assertEquals(expected.similarityTo(ordinal), actual.similarityTo(ordinal));
                }
            }
        }
    }

    @Test
    void missingCandidateOverwritesOnlyTheRequestedRange()
    {
        try(final VectorFile file = this.open())
        {
            final var values = this.values(new MappedVectorValues(file, TYPES));
            final var target = TYPES.createFloatVector(new float[]{9f, 9f, 9f, 9f});
            values.getVectorInto(0, target, 1);
            values.getVectorInto(2, target, 1);
            assertEquals(9f, target.get(0));
            assertEquals(1e-6f, target.get(1));
            assertEquals(1e-6f, target.get(2));
            assertEquals(9f, target.get(3));
        }
    }

    @Test
    void scoringKeepsTheLeftOperandStableWhileReadingTheRight()
    {
        try(final VectorFile file = this.open())
        {
            final var provider = BuildScoreProvider.randomAccessScoreProvider(
                this.values(new MappedVectorValues(file, TYPES)), VectorSimilarityFunction.COSINE);
            final var score = provider.diversityScoreFunctionFor(0);
            assertEquals(0.5f, score.similarityTo(1));
            assertEquals(1f, score.similarityTo(0));
            assertEquals(0.5f, score.similarityTo(1));
            assertTrue(Float.isFinite(score.similarityTo(2)), "holes must still use a finite placeholder");
        }
    }

    @Test
    void buildWorkersHaveIndependentOperands() throws Exception
    {
        try(final VectorFile file = this.open(); final var workers = Executors.newFixedThreadPool(2))
        {
            final var provider = BuildScoreProvider.randomAccessScoreProvider(
                this.values(new MappedVectorValues(file, TYPES)), VectorSimilarityFunction.COSINE);
            final CyclicBarrier ready = new CyclicBarrier(2);
            final var first = workers.submit(() -> {
                for(int i = 0; i < 100; i++)
                {
                    final var score = provider.diversityScoreFunctionFor(0);
                    ready.await(10, TimeUnit.SECONDS);
                    assertEquals(0.5f, score.similarityTo(1));
                    assertEquals(1f, score.similarityTo(0));
                    ready.await(10, TimeUnit.SECONDS);
                }
                return null;
            });
            final var second = workers.submit(() -> {
                for(int i = 0; i < 100; i++)
                {
                    final var score = provider.diversityScoreFunctionFor(1);
                    ready.await(10, TimeUnit.SECONDS);
                    assertEquals(0.5f, score.similarityTo(0));
                    assertEquals(1f, score.similarityTo(1));
                    ready.await(10, TimeUnit.SECONDS);
                }
                return null;
            });
            first.get(30, TimeUnit.SECONDS);
            second.get(30, TimeUnit.SECONDS);
        }
    }

    @Test
    void copiesStillObserveTheSameFrozenGenerationAndRespectDestinationOffsets()
    {
        try(final VectorFile file = this.open())
        {
            final GenerationVectorValues generation = new GenerationVectorValues(file, TYPES);
            final RandomAccessVectorValues copy = this.values(generation).copy();
            generation.freeze(Map.of());
            generation.preserve(0, file.read(0));
            file.write(0, new float[]{0f, 1f}, Vectorizer.NO_KEY);
            final VectorFloat<?> target = TYPES.createFloatVector(new float[]{9f, 9f, 9f, 9f});
            copy.getVectorInto(0, target, 1);
            assertEquals(9f, target.get(0));
            assertEquals(1f, target.get(1));
            assertEquals(0f, target.get(2));
            assertEquals(9f, target.get(3));
            assertEquals(1f, copy.getVector(0).get(0));
        }
    }

    /**
     * jVector's native vector type, which the default provider of 4.0.2 uses on Linux: {@code get()} is a
     * {@code MemorySegment}, not a {@code float[]}, yet it is backed by one ({@code FloatArray}). Its provider is
     * plain Java and creates heap-backed vectors, so this covers that type on every platform, not only where
     * libjvector loads.
     */
    private static final VectorTypeSupport NATIVE = new MemorySegmentVectorProvider();

    @Test
    void nativeVectorsAreReusedWithoutCallingTheAllocatingRead()
    {
        try(final VectorFile file = this.open())
        {
            final MappedVectorValues mapped = new MappedVectorValues(file, NATIVE)
            {
                @Override
                public VectorFloat<?> getVector(final int ordinal)
                {
                    fail("present vectors must be copied into the destination, not read as vectors");
                    return null;
                }
            };
            final RandomAccessVectorValues values =
                new ReusableVectorValues(new NullSafeVectorValues(mapped, 2, NATIVE), NATIVE);
            final VectorFloat<?> first = values.getVector(0);
            assertFalse(first.get() instanceof float[], "not the array-backed type this test is about");
            assertEquals(1f, first.get(0));
            assertEquals(0f, first.get(1));
            assertSame(first, values.getVector(1));
            assertEquals(0f, first.get(0));
            assertEquals(1f, first.get(1));
        }
    }

    @Test
    void mappedValuesCopyIntoANativeDestinationAtAnOffset()
    {
        try(final VectorFile file = this.open())
        {
            final MappedVectorValues mapped = new MappedVectorValues(file, NATIVE);
            final VectorFloat<?> target = NATIVE.createFloatVector(new float[]{9f, 9f, 9f, 9f});
            mapped.getVectorInto(0, target, 1);
            assertEquals(9f, target.get(0));
            assertEquals(1f, target.get(1));
            assertEquals(0f, target.get(2));
            assertEquals(9f, target.get(3));
            assertThrows(IllegalArgumentException.class, () -> mapped.getVectorInto(2, target, 0));
            assertEquals(9f, target.get(0), "an absent vector leaves the destination unchanged");
        }
    }
}
