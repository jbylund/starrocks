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

package com.starrocks.pg.compat;

import com.starrocks.metric.LongCounterMetric;

/** Counter handle for WS4 that keeps the metric class out of the catalog package. */
public final class CompatWs4Metrics {
    private final LongCounterMetric metric;

    private CompatWs4Metrics(LongCounterMetric metric) {
        this.metric = metric;
    }

    /** Registers the counter through {@link CompatMetrics}. */
    public static CompatWs4Metrics counter(String name, String description) {
        return new CompatWs4Metrics(CompatMetrics.counter(name, description));
    }

    public void increment() {
        metric.increase(1L);
    }
}
