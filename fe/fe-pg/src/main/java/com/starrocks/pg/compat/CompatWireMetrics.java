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

/** WS2 addition to {@link CompatMetrics}: a counter handle that hides the core metric type. */
public final class CompatWireMetrics {
    private CompatWireMetrics() {
    }

    /** A registered counter. */
    public static final class Counter {
        private final LongCounterMetric metric;

        private Counter(LongCounterMetric metric) {
            this.metric = metric;
        }

        public void increase(long delta) {
            metric.increase(delta);
        }
    }

    public static Counter counter(String name, String description) {
        return new Counter(CompatMetrics.counter(name, description));
    }
}
