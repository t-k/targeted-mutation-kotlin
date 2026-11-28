#!/usr/bin/env bash
set -euo pipefail

# Head-to-head benchmark: PIT (Pitest) vs targeted-mutation-kotlin on the same Kotlin/JVM Gradle project.
ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
BENCH_DIR="$(mktemp -d "${TMPDIR:-/tmp}/tmt-pit-bench.XXXXXX")"
trap 'rm -rf "$BENCH_DIR"' EXIT

echo "=== Building targeted-mutation-kotlin CLI ==="
(cd "$ROOT_DIR" && ./gradlew compileNativeSimd installDist -q)
TMT_BIN="$ROOT_DIR/build/install/targeted-mutation-kotlin/bin/targeted-mutation-kotlin"

cat > "$BENCH_DIR/settings.gradle.kts" <<'EOF'
rootProject.name = "pit-vs-tmt-bench"
EOF

cat > "$BENCH_DIR/build.gradle.kts" <<'EOF'
plugins {
    kotlin("jvm") version "2.0.21"
    id("info.solidsoft.pitest") version "1.15.0"
}

repositories {
    mavenCentral()
}

dependencies {
    testImplementation(platform("org.junit:junit-bom:5.11.4"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
    useJUnitPlatform()
}

pitest {
    junit5PluginVersion.set("1.2.1")
    pitestVersion.set("1.17.1")
    targetClasses.set(listOf("bench.*"))
    targetTests.set(listOf("bench.*"))
    threads.set(4)
    outputFormats.set(listOf("XML"))
    timestampedReports.set(false)
}
EOF

mkdir -p "$BENCH_DIR/src/main/kotlin/bench" "$BENCH_DIR/src/test/kotlin/bench"

cat > "$BENCH_DIR/src/main/kotlin/bench/Commerce.kt" <<'EOF'
package bench

object Pricing {
    fun freeShipping(price: Int): Boolean = price >= 5000
    fun vipDiscount(points: Int): Boolean = points >= 1000
    fun bulkTier(qty: Int): Int {
        if (qty >= 100) return 20
        if (qty >= 50) return 10
        if (qty >= 10) return 5
        return 0
    }
    fun netPrice(cents: Int, taxPct: Int): Int = (cents * (100 + taxPct)) / 100
    fun applyCoupon(price: Int, coupon: Int): Int {
        val reduced = price - coupon
        return if (reduced < 0) 0 else reduced
    }
    fun bitFlags(flags: Int, mask: Int): Int = (flags and mask) shl 1
    fun canCheckout(loggedIn: Boolean, hasItems: Boolean, verified: Boolean): Boolean =
        loggedIn && hasItems && verified
    fun label(name: String?): String = name ?: "guest"
    fun sumRange(n: Int): Int {
        var s = 0
        for (i in 0 until n) {
            s += i
        }
        return s
    }
    fun clampScore(score: Int, minVal: Int, maxVal: Int): Int {
        if (score < minVal) return minVal
        if (score > maxVal) return maxVal
        return score
    }
}
EOF

cat > "$BENCH_DIR/src/test/kotlin/bench/CommerceTest.kt" <<'EOF'
package bench

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class CommerceTest {
    @Test
    fun testShippingAndVip() {
        assertFalse(Pricing.freeShipping(4800))
        assertTrue(Pricing.freeShipping(5000))
        assertFalse(Pricing.vipDiscount(900))
        assertTrue(Pricing.vipDiscount(1000))
    }

    @Test
    fun testBulkTier() {
        assertEquals(0, Pricing.bulkTier(1))
        assertEquals(5, Pricing.bulkTier(10))
        assertEquals(10, Pricing.bulkTier(50))
        assertEquals(20, Pricing.bulkTier(100))
    }

    @Test
    fun testNetPriceAndCoupon() {
        assertEquals(110, Pricing.netPrice(100, 10))
        assertEquals(80, Pricing.applyCoupon(100, 20))
        assertEquals(0, Pricing.applyCoupon(10, 50))
    }

    @Test
    fun testFlagsAndCheckout() {
        assertEquals(4, Pricing.bitFlags(0x06, 0x02))
        assertTrue(Pricing.canCheckout(true, true, true))
        assertFalse(Pricing.canCheckout(false, true, true))
        assertEquals("guest", Pricing.label(null))
        assertEquals("alice", Pricing.label("alice"))
        assertEquals(6, Pricing.sumRange(4))
        assertEquals(0, Pricing.clampScore(-5, 0, 10))
        assertEquals(10, Pricing.clampScore(20, 0, 10))
        assertEquals(5, Pricing.clampScore(5, 0, 10))
    }
}
EOF

echo "=== Warm up Gradle dependencies & compile ==="
(cd "$BENCH_DIR" && gradle test -q)

echo "=== 1. PIT (Pitest 1.17.1, 4 threads, DEFAULTS) ==="
t0=$(python3 -c 'import time; print(time.time())')
(cd "$BENCH_DIR" && gradle pitest --rerun-tasks -q)
t1=$(python3 -c 'import time; print(time.time())')
pit_sec=$(python3 - "$t0" "$t1" <<'PY'
import sys
print(f"{float(sys.argv[2]) - float(sys.argv[1]):.3f}")
PY
)
pit_mutants=$(grep -c '<mutation ' "$BENCH_DIR/build/reports/pitest/mutations.xml" || true)
pit_killed=$(grep -c "status='KILLED'" "$BENCH_DIR/build/reports/pitest/mutations.xml" || true)
pit_survived=$(grep -c "status='SURVIVED'" "$BENCH_DIR/build/reports/pitest/mutations.xml" || true)
echo "PIT: ${pit_sec}s (mutants=${pit_mutants}, killed=${pit_killed}, survived=${pit_survived})"

echo "=== 2. targeted-mutation-kotlin (default targeted, -j 4) ==="
t0=$(python3 -c 'import time; print(time.time())')
"$TMT_BIN" analyze --root "$BENCH_DIR" -j 4 --format json --out "$BENCH_DIR/tmt-targeted.json" || true
t1=$(python3 -c 'import time; print(time.time())')
tmt_t_sec=$(python3 - "$t0" "$t1" <<'PY'
import sys
print(f"{float(sys.argv[2]) - float(sys.argv[1]):.3f}")
PY
)
python3 - "$BENCH_DIR/tmt-targeted.json" "$tmt_t_sec" <<'PY'
import json, sys
d = json.load(open(sys.argv[1]))
c = d['counts']
print(f"TMT (targeted): {sys.argv[2]}s (mutants={c['mutants_run']}, killed={c['killed']}, survived={c['survived']}, replays={c['mutation_replays']}, avoided={c['avoided']}, source_runs={c['source_runs']})")
PY

echo "=== 3. targeted-mutation-kotlin (--full, -j 4) ==="
t0=$(python3 -c 'import time; print(time.time())')
"$TMT_BIN" analyze --root "$BENCH_DIR" --full -j 4 --format json --out "$BENCH_DIR/tmt-full.json" || true
t1=$(python3 -c 'import time; print(time.time())')
tmt_f_sec=$(python3 - "$t0" "$t1" <<'PY'
import sys
print(f"{float(sys.argv[2]) - float(sys.argv[1]):.3f}")
PY
)
python3 - "$BENCH_DIR/tmt-full.json" "$tmt_f_sec" <<'PY'
import json, sys
d = json.load(open(sys.argv[1]))
c = d['counts']
print(f"TMT (full): {sys.argv[2]}s (mutants={c['mutants_run']}, killed={c['killed']}, survived={c['survived']}, replays={c['mutation_replays']}, avoided={c['avoided']}, source_runs={c['source_runs']})")
PY
