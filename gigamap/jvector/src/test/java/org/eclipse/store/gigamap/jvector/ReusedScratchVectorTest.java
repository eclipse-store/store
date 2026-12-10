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

import io.github.jbellis.jvector.graph.GraphIndexBuilder;
import io.github.jbellis.jvector.graph.ListRandomAccessVectorValues;
import io.github.jbellis.jvector.graph.NodesIterator;
import io.github.jbellis.jvector.graph.OnHeapGraphIndex;
import io.github.jbellis.jvector.quantization.MutablePQVectors;
import io.github.jbellis.jvector.quantization.ProductQuantization;
import io.github.jbellis.jvector.vector.VectorSimilarityFunction;
import io.github.jbellis.jvector.vector.VectorizationProvider;
import io.github.jbellis.jvector.vector.types.VectorFloat;
import io.github.jbellis.jvector.vector.types.VectorTypeSupport;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Guards the rebuild's reused scratch vector, used directly against jVector the way
 * {@code VectorIndex.Default#insertFromFile} and {@code VectorIndex.Default#encodeRebuildCodes} use it:
 * {@code GraphIndexBuilder.addGraphNode} and {@code MutablePQVectors.encodeAndSet} must consume a vector
 * synchronously, within the call, and must never retain it. If a jVector upgrade starts keeping the
 * vector or defers work, overwriting the one shared array after each call corrupts the inserts and codes
 * here and this test fails - in production that corruption would be silent (wrong edges or wrong PQ
 * codes, dropped recall). Recheck on every jVector upgrade.
 * <p>
 * The tests use the default provider, whose vectors wrap the passed array without copying (the array
 * and memory-segment backed types do); the first test pins that precondition, so this guard cannot pass
 * vacuously on a platform whose provider copies.
 */
class ReusedScratchVectorTest
{
    private static final VectorTypeSupport TYPES = VectorizationProvider.getInstance().getVectorTypeSupport();

    private static final int NODE_COUNT = 300;
    private static final int DIMENSION  = 16 ;

    @Test
    void scratchVectorsWrapTheReusedArray()
    {
        final float[]         scratch = new float[]{1f, 0f};
        final VectorFloat<?>  vector  = TYPES.createFloatVector(scratch);
        scratch[0] = 9f;
        assertEquals(9f, vector.get(0), "precondition: the vector must wrap the array, not copy it");
    }

    @Test
    void addGraphNodeWithReusedScratchArrayBuildsTheSameGraphAsSeparateArrays() throws IOException
    {
        final float[][] raw = randomVectors();
        try(
            final GraphIndexBuilder separate = this.buildGraph(raw, false);
            final GraphIndexBuilder reused   = this.buildGraph(raw, true )
        )
        {
            this.assertSameGraph((OnHeapGraphIndex)separate.getGraph(), (OnHeapGraphIndex)reused.getGraph());
        }
    }

    @Test
    void encodeAndSetWithReusedScratchArrayWritesTheSameCodesAsSeparateArrays()
    {
        final float[][] raw = randomVectors();
        // One trained codebook, shared by both code stores, so only the vectors handed to encodeAndSet differ.
        final ProductQuantization codebook = ProductQuantization.compute(
            new ListRandomAccessVectorValues(this.freshVectors(raw), DIMENSION),
            DIMENSION / 4,
            256,
            true // use the global centroid below 64 dimensions, as PQCompressionManager does
        );
        final MutablePQVectors separate = new MutablePQVectors(codebook);
        final MutablePQVectors reused   = new MutablePQVectors(codebook);
        final float[]          scratch  = new float[DIMENSION];
        for(int i = 0; i < NODE_COUNT; i++)
        {
            separate.encodeAndSet(i, TYPES.createFloatVector(Arrays.copyOf(raw[i], DIMENSION)));

            System.arraycopy(raw[i], 0, scratch, 0, DIMENSION);
            reused.encodeAndSet(i, TYPES.createFloatVector(scratch));
            Arrays.fill(scratch, -999f); // poison: a retained vector must not survive into the next call
        }
        for(int i = 0; i < NODE_COUNT; i++)
        {
            final int ordinal = i;
            assertTrue(
                separate.get(i).equalTo(reused.get(i)),
                () -> "PQ code of ordinal " + ordinal + " differs between separate and reused scratch arrays"
            );
            assertTrue(
                codebook.encode(TYPES.createFloatVector(Arrays.copyOf(raw[i], DIMENSION))).equalTo(reused.get(i)),
                () -> "PQ code of ordinal " + ordinal + " is not the serial encoding of its vector"
            );
        }
    }

    /**
     * Sequentially builds a graph over {@code raw} with a fresh builder (whose level random is seeded, so
     * two builds with the same inserts are comparable). With {@code reuseScratch} every inserted vector
     * wraps the one shared array, overwritten with the next vector before the next insert and poisoned
     * after each insert; the builder's own values always hold separate copies, so only a retained
     * inserted vector can corrupt the graph.
     */
    private GraphIndexBuilder buildGraph(final float[][] raw, final boolean reuseScratch)
    {
        final List<VectorFloat<?>>   values  = this.freshVectors(raw);
        final GraphIndexBuilder      builder =
            new GraphIndexBuilder(
                new ListRandomAccessVectorValues(values, DIMENSION),
                VectorSimilarityFunction.EUCLIDEAN,
                16,
                100,
                1.2f,
                1.2f,
                true
            );
        final float[] scratch = new float[DIMENSION];
        for(int i = 0; i < NODE_COUNT; i++)
        {
            if(reuseScratch)
            {
                System.arraycopy(raw[i], 0, scratch, 0, DIMENSION);
                builder.addGraphNode(i, TYPES.createFloatVector(scratch));
                Arrays.fill(scratch, -999f); // poison: a retained vector must not survive into the next call
            }
            else
            {
                builder.addGraphNode(i, values.get(i));
            }
        }
        return builder;
    }

    private void assertSameGraph(final OnHeapGraphIndex expected, final OnHeapGraphIndex actual)
    {
        assertEquals(expected.entryNode().node, actual.entryNode().node, "entry node");
        assertEquals(expected.entryNode().level, actual.entryNode().level, "entry node level");
        assertEquals(expected.getMaxLevel(), actual.getMaxLevel(), "max level");
        for(int node = 0; node < NODE_COUNT; node++)
        {
            assertEquals(
                expected.getMaxLevelForNode(node),
                actual.getMaxLevelForNode(node),
                "level of node " + node
            );
            for(int level = 0; level <= expected.getMaxLevelForNode(node); level++)
            {
                assertEquals(
                    this.neighbors(expected, level, node),
                    this.neighbors(actual, level, node),
                    "neighbors of node " + node + " at level " + level
                );
            }
        }
    }

    private List<Integer> neighbors(final OnHeapGraphIndex graph, final int level, final int node)
    {
        final List<Integer>  neighbors = new ArrayList<>();
        final NodesIterator iterator   = graph.getNeighborsIterator(level, node);
        while(iterator.hasNext())
        {
            neighbors.add(iterator.nextInt());
        }
        return neighbors;
    }

    private List<VectorFloat<?>> freshVectors(final float[][] raw)
    {
        final List<VectorFloat<?>> vectors = new ArrayList<>(NODE_COUNT);
        for(final float[] vector : raw)
        {
            vectors.add(TYPES.createFloatVector(Arrays.copyOf(vector, DIMENSION)));
        }
        return vectors;
    }

    private static float[][] randomVectors()
    {
        final Random  random = new Random(42L);
        final float[][] vectors = new float[NODE_COUNT][];
        for(int i = 0; i < NODE_COUNT; i++)
        {
            final float[] vector = new float[DIMENSION];
            for(int d = 0; d < DIMENSION; d++)
            {
                vector[d] = random.nextFloat();
            }
            vectors[i] = vector;
        }
        return vectors;
    }
}
