# search-roaring-bitmap-filter-plugin

A custom search (Elasticsearch and Opensearch) plugin that uses RoaringBitmap to provide very fast
filtering operations over document attributes (for example: security attributes,
access-control sets, feature flags, or any other set-like metadata stored per
document). The plugin exposes a small script engine that performs set
operations (contains, contained-by, overlap, equality) between an indexed
document's bitmap and a reference bitmap supplied at query time, plus an
opt-in native `roaring_bitmap` query that can use Lucene's query cache.

Goals
 - Fast membership and set operations using RoaringBitmap binary representations
 - Low-overhead script integration with search-time filtering
 - Simple packaging so the plugin can be installed into an ES 9.5.7 node or OS 3.10.1 node

Key files and layout
 - `es/src/main/java/io/github/maiorsi/elasticsearch/RoaringBitmapFilterPlugin.java`
	 — Elasticsearch plugin implementation and script engine.
 - `es/src/main/java/io/github/maiorsi/elasticsearch/RoaringBitmapCodec.java`
	 — no-copy doc-value decoding, including the standard ES/OS `binary`
	 envelope and raw/fixed layouts.
 - `es/src/main/java/io/github/maiorsi/elasticsearch/Operation.java` — set
	 operations, including the compound "empty or ..." variants.
 - `es/src/main/java/io/github/maiorsi/elasticsearch/RoaringBitmapMatcher.java`
	 — platform-independent per-document matching used by the script.
 - `es/src/main/java/io/github/maiorsi/elasticsearch/RoaringBitmapQueryBuilder.java`
	 — opt-in native `roaring_bitmap` query builder and XContent parser.
 - `es/src/main/java/io/github/maiorsi/elasticsearch/RoaringBitmapQuery.java`
	 — cacheable Lucene query backing the native query DSL.
 - `es/src/assembly/plugin-descriptor.properties` — ES plugin descriptor (classname,
	 ES/java version, name, version) included in the distribution zip.
 - `es/build.gradle.kts` — ES module build config (produces `es/build/distributions/es-rb-plugin.zip` via `:es:distZip`).
 - `os/src/main/java/io/github/maiorsi/opensearch/RoaringBitmapFilterPlugin.java` — OpenSearch variant of the same plugin.
 - `os/src/assembly/plugin-descriptor.properties` — OS plugin descriptor (opensearch/java version, name, version).
 - `os/build.gradle.kts` — OS module build config (produces `os/build/distributions/os-rb-plugin.zip` via `:os:distZip`).
 - `docker/es.dockerfile`, `docker/os.dockerfile` and `docker-compose.yml` — sample
	 Docker setup to run Elasticsearch 9.5.7 / OpenSearch 3.10.1 with the built
	 plugins installed.
 - `build.gradle.kts` (root) — convenience Gradle task `dockerComposeUp` which
	depends on `:es:distZip`.

Features / supported operations
 - CONTAINS (aliases: `@>`, `contains`) — document bitmap contains reference
 - IS_CONTAINED_BY (aliases: `<@`, `is_contained_by`) — document bitmap is
	 contained by reference
 - OVERLAP (aliases: `&&`, `overlap`) — bitmaps intersect
 - EQUAL (aliases: `=`, `equal`) — bitmaps are equal
 - NOT_EQUAL (aliases: `<>`, `not_equal`) — bitmaps differ
 - Compound "empty or ..." operations, which fold the common
	 `should: [ equals-empty, operation ]` pair into one script invocation:
	 `EMPTY_OR_CONTAINS` (`=?@>`, `empty_or_contains`),
	 `EMPTY_OR_IS_CONTAINED_BY` (`=?<@`, `empty_or_is_contained_by`),
	 `EMPTY_OR_OVERLAP` (`=?&&`, `empty_or_overlap`) and
	 `EMPTY_OR_EQUAL` (`=?=`, `empty_or_equal`).

Documents that do not have a value in the configured field are denied. A
document value that cannot be decoded is denied and logged (rate limited);
pass `strict: true` to fail the search instead.

How the script is called
 - Script engine type: `roaring_bitmap`
 - Script source/name expected by the engine: `roaring_bitmap_filter`

This means you can use a script in a query like:

```json
{
	"query": {
		"bool": {
			"filter": [
				{
					"script": {
						"script": {
							"lang": "roaring_bitmap",
							"source": "roaring_bitmap_filter",
							"params": {
								"field": "security_attrs",
								"terms": "<BASE64_ROARING_BITMAP>",
								"operation": "@>"
							}
						}
					}
				}
			]
		}
	}
}
```

Parameters
 - `field` (string) — the binary doc-values field name containing serialized
	 RoaringBitmap bytes for each document (the code expects binary doc values).
 - `terms` (string) — base64-encoded serialized RoaringBitmap used as the
	 reference bitmap for the operation.
 - `operation` (string) — one of the supported operators/symbols or textual
	 aliases (see supported operations above).
 - `layout` (string, optional, default `auto`) — how the serialized bitmap is
	 wrapped inside the doc value:
	 - `auto` — first try the standard Elasticsearch/OpenSearch `binary` field
		 envelope in O(1), then fall back to scanning for the RoaringBitmap
		 cookie. This keeps existing custom layouts working.
	 - `binary` — require the standard `binary` field envelope
		 (`[VInt valueCount][VInt length][bitmap]`). Use this for normal
		 `"type": "binary"` mappings.
	 - `raw` — the doc value is the naked serialized bitmap (offset 0).
	 - `fixed` — use `header_bytes` as a constant prefix length.
 - `header_bytes` (integer, optional) — a fixed prefix length. Only meaningful
	 with `layout: "fixed"`; `-1` is auto and `-2` requires the binary
	 envelope. Do **not** use `header_bytes: 0` for a standard `binary` field:
	 its header is variable-length.
 - `strict` (boolean, optional, default `false`) — when `true`, a malformed
	 doc value fails the search; otherwise the document is denied and a
	 rate-limited warning is logged.

Native `roaring_bitmap` query (opt-in)
 - The same filtering is also exposed as a first-class query. It is additive:
	 the existing `roaring_bitmap_filter` script keeps working unchanged.
 - Unlike the script, the native query is a `ConstantScoreWeight` marked
	 cacheable, so a reference bitmap reused across searches can be served from
	 Lucene's query cache. Put it inside `bool.filter` (or `constant_score`).

```json
{
	"query": {
		"bool": {
			"filter": [
				{
					"roaring_bitmap": {
						"field": "security_attrs",
						"terms": "<BASE64_ROARING_BITMAP>",
						"operation": "@>",
						"layout": "binary"
					}
				}
			]
		}
	}
}
```

 - It accepts the same `field`, `terms`, `operation`, `layout`,
	 `header_bytes` and `strict` parameters as the script, plus the standard
	 `boost` and `_name`.
 - The query is registered by the plugin via `SearchPlugin.getQueries()`; it
	 requires no mapping change and no reindex. Migrate per request (or behind
	 an application-level rollout flag) by replacing the `script` clause with a
	 `roaring_bitmap` clause.
 - Because the cache key includes the raw `terms` string, `operation`,
	 `header_bytes` and `strict`, serialise the reference bitmap identically on
	 every request (e.g. always call `runOptimize()` or never call it) to get
	 cache hits. The cache is per segment and is invalidated by refresh or
	 merge.

Confirming the doc-value layout
 - A standard Elasticsearch/OpenSearch `"type": "binary"` field stores doc
	 values as `[VInt valueCount][VInt length][serialized bitmap]` (see
	 `BinaryFieldMapper.CustomBinaryDocValuesField`). For one bitmap this looks
	 like `01 26 3a30...` for a 38-byte bitmap — a 2–6 byte header whose size
	 depends on the bitmap length. A fixed offset is therefore wrong for this
	 mapping.
 - `layout: "binary"` (or the default `auto`) reads this envelope without a
	 byte-by-byte scan. `layout: "raw"` is for writers that store the bare
	 serialized bitmap.
 - To confirm against a running index without changing data, run a small
	 query twice with `strict: true`: once with `layout: "binary"` and once
	 with `layout: "raw"`. The correct layout returns hits; the wrong one fails
	 with a malformed-doc-value error. `auto` is a safe fallback that accepts
	 either.

Performance notes
 - Prefer the native `roaring_bitmap` query over the script when the same
	 reference bitmap is reused across searches: it is cacheable and can skip
	 per-document doc-value decoding on a cache hit.
 - Put the script inside `bool.filter` (or `constant_score`) rather than a
	 scoring `bool.should`, so the result can be cached and does not contribute
	 to scores.
 - Pass `layout: "binary"` (or leave the default `auto`) for a standard
	 `binary` field; it avoids the cookie scan. Use `layout: "raw"` only when
	 the doc value is the bare serialized bitmap.
 - Use the compound `EMPTY_OR_*` operation instead of two `should` clauses to
	 halve script invocations and bitmap deserialisations.
 - Serialise the reference bitmap the same way every time (for example always
	 call `runOptimize()` or never call it). Equal bitmaps with different
	 container encodings produce different cache keys.
 - The included benchmark measures both decode strategies and a mutable vs
	 `ImmutableRoaringBitmap` comparison. The zero-copy immutable view removes
	 per-document allocation but is not enabled by default: its operation cost
	 depends on bitmap size and the mix of match/no-match, so validate it
	 against real data before switching.

How to build (local)

You can build either variant independently.

1. Build the Elasticsearch plugin and create its plugin zip:

```fish
./gradlew :es:build :es:distZip
```

2. Build the OpenSearch plugin and create its plugin zip:

```fish
./gradlew :os:build :os:distZip
```

3. Verify a produced zip contains the plugin class by inspecting it manually (example for ES):

```fish
unzip -l es/build/distributions/es-rb-plugin.zip
unzip -d /tmp/es-rb-plugin es/build/distributions/es-rb-plugin.zip
find /tmp/es-rb-plugin -type f -name "*.jar" -exec jar tf {} \; | grep RoaringBitmapFilterPlugin.class
```

Performance / benchmarking
 - Each module has a dependency-free benchmark that indexes a synthetic corpus
	 and reports per-document latency/allocation for the supported operations,
	 plus a decode-strategy micro-benchmark and a native-query cache comparison:

```fish
./gradlew :es:benchmark
./gradlew :os:benchmark
```

 - It uses only the existing Lucene/RoaringBitmap test dependencies — no JMH or
	 additional libraries. Compare runs on the same JVM and machine.

Run with Docker Compose
 - The repository includes a `docker/es.dockerfile` for Elasticsearch and a `docker/os.dockerfile` for Opensearch and a `docker-compose.yml`.
	The Dockerfile installs the generated plugin zips into an Elasticsearch 9.5.7 image and Opensearch 3.10.1 image respectively.

Simplest (rebuild and run):

```fish
# build the zip and start ES (this root task depends on :es:distZip)
./gradlew dockerComposeUp
```

Notes
 - The Dockerfile expects `es/build/distributions/es-rb-plugin.zip` to exist
	when the image builds. If you prefer not to rebuild the image on every
	change, we can switch to installing the plugin at container runtime from a
	 mounted volume instead.

Building RoaringBitmaps for use as `terms`
 - The `terms` parameter must be a base64 string of a serialized RoaringBitmap.
	 Example Java snippet to create and serialize a bitmap (for preparing test
	 data outside ES):

```java
RoaringBitmap rb = new RoaringBitmap();
rb.add(1);
rb.add(42);
ByteArrayOutputStream baos = new ByteArrayOutputStream();
rb.runOptimize();
rb.serialize(new DataOutputStream(baos));
String b64 = Base64.getEncoder().encodeToString(baos.toByteArray());
System.out.println(b64);
```

Development tips
 - Source is placed in `es/src/main/java/...`. If you rename packages, ensure
	the `plugin-descriptor.properties` `classname` entry is updated to match
	 the new FQN and that the `distZip` includes the jar containing the class.
 - The root Gradle task `dockerComposeUp` depends on `:es:distZip` so it will
	build the plugin before running Docker Compose; if packaging is incorrect
	you'll need to rebuild the plugin zip and inspect it manually.

Acknowledgements
 - This project was inspired by and builds on ideas from `fastfilter-elasticsearch-plugin` by Luís Sena.
	 See: https://github.com/lsena/fastfilter-elasticsearch-plugin

License
 - See the repository `LICENSE` included in this project.

Contact / contributions
 - Pull requests and issues are welcome. For faster iteration when working on
	 the plugin, prefer running ES locally via the provided Docker Compose setup
	 and reusing the `:es:distZip` -> `docker compose up --build` workflow.


