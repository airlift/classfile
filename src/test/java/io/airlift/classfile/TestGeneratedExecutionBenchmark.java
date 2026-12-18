/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.airlift.classfile;

import org.junit.jupiter.api.Test;

import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;

class TestGeneratedExecutionBenchmark
{
    @Test
    void testWideScopeBenchmarkShapes()
            throws Throwable
    {
        BenchmarkGeneratedExecution benchmark = new BenchmarkGeneratedExecution();
        for (int localCount : new int[] {256, 512}) {
            BenchmarkGeneratedExecution.WideScopeData data = new BenchmarkGeneratedExecution.WideScopeData();
            data.localCount = localCount;
            data.setup();
            long expected = Arrays.stream(data.values).sum();
            assertThat(benchmark.wideScope(data)).isEqualTo(expected + 1);
            Arrays.fill(data.values, 0);
            data.values[localCount - 1] = Long.MAX_VALUE;
            assertThat(benchmark.wideScope(data)).isEqualTo(Long.MIN_VALUE);
            Arrays.fill(data.values, 0);
            data.values[1] = Long.MAX_VALUE;
            data.values[2] = Long.MIN_VALUE;
            assertThat(benchmark.wideScope(data)).isZero();
            assertThat(benchmark.wideScope(data)).isEqualTo(1);
        }
    }

    @Test
    void testLambdaBenchmarkShapes()
            throws ReflectiveOperationException
    {
        BenchmarkGeneratedExecution benchmark = new BenchmarkGeneratedExecution();
        for (BenchmarkGeneratedExecution.LambdaShape shape : BenchmarkGeneratedExecution.LambdaShape.values()) {
            for (BenchmarkGeneratedExecution.LambdaBoundary boundary : BenchmarkGeneratedExecution.LambdaBoundary.values()) {
                BenchmarkGeneratedExecution.LambdaData data = new BenchmarkGeneratedExecution.LambdaData();
                data.lambdaShape = shape;
                data.lambdaBoundary = boundary;
                data.setup();
                assertThat(benchmark.hiddenLambda(data)).isNotZero();
            }
        }
    }

    @Test
    void testFlatHashBenchmarkShapes()
            throws ReflectiveOperationException
    {
        BenchmarkGeneratedExecution benchmark = new BenchmarkGeneratedExecution();
        for (BenchmarkGeneratedExecution.FlatHashShape shape : BenchmarkGeneratedExecution.FlatHashShape.values()) {
            for (BenchmarkGeneratedExecution.FlatHashPlanning planning : BenchmarkGeneratedExecution.FlatHashPlanning.values()) {
                for (int fieldCount : new int[] {32, 50, 64}) {
                    BenchmarkGeneratedExecution.FlatHashData data = new BenchmarkGeneratedExecution.FlatHashData();
                    data.flatHashShape = shape;
                    data.planning = planning;
                    data.fieldCount = fieldCount;
                    data.setup();
                    assertThat(benchmark.flatHashLike(data)).isTrue();
                }
            }
        }
    }
}
