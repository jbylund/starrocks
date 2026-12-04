// Copyright 2021-present StarRocks, Inc. All rights reserved.
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
//     https://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.
package com.starrocks.pg.api;
package com.starrocks.pg.compat;

import com.starrocks.metric.LongCounterMetric;
import com.starrocks.metric.Metric;
import com.starrocks.metric.MetricRepo;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

public class CompatMetricsTest {
    @Test
    public void testPrefixIsRequired() {
        Assertions.assertThrows(IllegalArgumentException.class, () -> CompatMetrics.counter("connections", "x"));
        Assertions.assertThrows(IllegalArgumentException.class,
                () -> CompatMetrics.gauge("connections", "x", () -> 1L));
    }

    @Test
    public void testRegisterCounterAndGauge() {
        MetricRepo.init();
        LongCounterMetric counter = CompatMetrics.counter("pg_test_counter_total", "test");
        counter.increase(2L);
        AtomicLong source = new AtomicLong(5);
        CompatMetrics.gauge("pg_test_gauge", "test", source::get);
        List<Metric> counters = MetricRepo.getMetricsByName("pg_test_counter_total");
        Assertions.assertEquals(1, counters.size());
        Assertions.assertEquals(2L, counters.get(0).getValue());
        source.set(9);
        Assertions.assertEquals(9L, MetricRepo.getMetricsByName("pg_test_gauge").get(0).getValue());
    }
}
