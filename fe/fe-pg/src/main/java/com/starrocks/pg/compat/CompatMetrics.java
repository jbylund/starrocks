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

import com.starrocks.metric.GaugeMetric;
import com.starrocks.metric.LongCounterMetric;
import com.starrocks.metric.Metric.MetricUnit;
import com.starrocks.metric.MetricRepo;

import java.util.function.Supplier;

/**
 * Facade over {@link MetricRepo}. Every fe-pg metric is registered here, and its name starts with
 * {@value #PREFIX}. Used by all workstreams.
 */
public final class CompatMetrics {
    public static final String PREFIX = "pg_";

    private CompatMetrics() {
    }

    /** Registers a counter on /metrics and returns it. */
    public static LongCounterMetric counter(String name, String description) {
        LongCounterMetric metric = new LongCounterMetric(checkName(name), MetricUnit.REQUESTS, description);
        MetricRepo.addMetric(metric);
        return metric;
    }

    /** Registers a gauge that is read from {@code value} on every scrape. */
    public static GaugeMetric<Long> gauge(String name, String description, Supplier<Long> value) {
        GaugeMetric<Long> metric = new GaugeMetric<Long>(checkName(name), MetricUnit.NOUNIT, description) {
            @Override
            public Long getValue() {
                return value.get();
            }
        };
        MetricRepo.addMetric(metric);
        return metric;
    }

    static String checkName(String name) {
        if (!name.startsWith(PREFIX)) {
            throw new IllegalArgumentException("fe-pg metric names start with " + PREFIX + ": " + name);
        }
        return name;
    }
}
