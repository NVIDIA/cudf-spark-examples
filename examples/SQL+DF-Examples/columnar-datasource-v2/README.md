# Columnar DataSource V2 Example

This example is a small [DataSource V2](https://spark.apache.org/docs/latest/api/java/org/apache/spark/sql/connector/read/package-summary.html)
source, `textlines`, that reads text files line by line on the CPU and returns columnar batches
backed by [Apache Arrow](https://arrow.apache.org/) vectors. With the
[NVIDIA cuDF plugin for Apache Spark](https://nvidia.github.io/cudf-spark/), the batches go to
the GPU through `HostColumnarToGpu`, and the rest of the query runs on the GPU.

Spark already reads text files, so the format is only a stand-in. The same pattern applies to a
format that Spark cannot read: decode it on the CPU into Arrow vectors, and let the plugin move
the batches to the GPU.

## What the example shows

- The DataSource V2 read path: `TableProvider`, `Table` with `SupportsRead`, `ScanBuilder` with
  column pruning, `Scan`/`Batch` with input partitions that pack Hadoop splits like Spark's file
  sources, and a `PartitionReaderFactory` whose `supportColumnarReads` returns `true`.
- A `PartitionReader<ColumnarBatch>` that fills Arrow vectors of three types: `BIGINT`, `STRING`
  and `BINARY`.
- How the batches reach the GPU, and what to look for in the plan.

The source returns these columns:

| Column | Type | Description |
|--------|------|-------------|
| `offset` | `BIGINT` | Hadoop record offset. For uncompressed files this is the byte offset of the line. Do not use it to seek in a compressed file. |
| `line` | `STRING` | The line, without the line terminator |
| `bytes` | `BINARY` | The same bytes as `line`, only with the option `includeBytes=true` |

Options:

| Option | Default | Description |
|--------|---------|-------------|
| `includeBytes` | `false` | Add the `bytes` column |
| `maxPartitionBytes` | `spark.sql.files.maxPartitionBytes` | Target input size per partition, scaled by default parallelism when unset. Hadoop split boundaries, minimum split sizes and unsplittable files can exceed this target. |
| `maxBatchBytes` | `2m` | Soft limit on line bytes per batch, excluding terminators. A larger line gets its own batch. |
| `maxBatchRows` | `131072` | Largest number of lines in one batch |

Other options are passed to Hadoop, like the options of Spark's file sources, for example
`fs.s3a.endpoint`.

## Build

Requires Java 8 or later and Maven. The unit tests run Spark locally on the CPU.

```shell
mvn package
```

This produces the jar `target/columnar-datasource-v2-example-<version>.jar`. The source only uses
Spark Java APIs, so the jar has no Scala binary dependency and does not depend on the cuDF plugin.
The example is built against Spark 3.5.2 and was tested with Spark 3.5.2 and 4.2.0.

## Run

[demo.py](demo.py) reads existing input by default. To create a sample and run the query on the
CPU, pass `--generate` with a new directory. Spark refuses to overwrite an existing path.

```shell
EXAMPLE_JAR=target/columnar-datasource-v2-example-26.12.0-SNAPSHOT.jar
$SPARK_HOME/bin/spark-submit \
  --jars "$EXAMPLE_JAR" \
  demo.py --generate file:///tmp/textlines-demo
```

To read the same sample on the GPU, omit `--generate` and set `PLUGIN_JAR` to the cuDF plugin
jar for your Spark and Scala versions (`_2.12` for Spark 3.5 here, `_2.13` for Spark 4.x).
The artifact name changed from `rapids-4-spark` in 26.10 to `cudf-spark` in 26.12. See the
[getting started guides](https://docs.nvidia.com/spark-rapids/user-guide/latest/getting-started/overview.html):

```shell
PLUGIN_JAR=/path/to/cudf-spark_2.12-26.12.0-SNAPSHOT-cuda12.jar
$SPARK_HOME/bin/spark-submit \
  --jars "$PLUGIN_JAR,$EXAMPLE_JAR" \
  --conf spark.plugins=com.nvidia.spark.SQLPlugin \
  demo.py file:///tmp/textlines-demo
```

The demo groups lines by length and prints the result and the final physical plan. In Scala or
Python, the source is used like any other:

```python
df = spark.read.format("textlines").option("includeBytes", "true").load(path)
```

With the plugin, the scan is followed by `HostColumnarToGpu`, and the operators above it run on
the GPU:

```
GpuHashAggregate (keys=[_groupingexpression#20], functions=[partial_gpucount(1, false), ...])
+- GpuProject [offset#0L, line#1, bytes#2, length(line#1) AS _groupingexpression#20], true
   +- HostColumnarToGpu targetsize(1073741824)
      +- BatchScan textlines[offset#0L, line#1, bytes#2] TextLinesScan(file:///tmp/textlines-demo)
```

For comparison, `spark.read.text` returns rows, so its scan is followed by
`GpuRowToColumnarExec`, which converts the data row by row.

## How the batches reach the GPU

`HostColumnarToGpu` combines the host batches of a task into GPU batches of about
`spark.rapids.sql.batchSizeBytes` and copies them to the GPU. So the batches of the source can be
small; a few MiB each is enough. A task does not combine batches with other tasks, so the source
packs small files into one partition, as Spark's file sources do.

Starting with version 26.12, the plugin copies each batch's fixed-width, string and binary Arrow
vectors into its own host columns in bulk, without retaining the source buffers. In 26.10, a
schema with a binary column is copied value by value. Without that column, the plugin can retain
the Arrow buffers of several batches until it builds a GPU batch. Unused capacity in those
buffers still counts toward peak host memory.

## Writing your own source

Points that this example handles, and that matter for any columnar source:

- **Return Arrow vectors for every column.** `ArrowColumnVector` is what the plugin copies in
  bulk. Other `ColumnVector` implementations are copied value by value.
- **Give each batch new vectors.** [TextLinesColumnarReader](src/main/java/com/nvidia/spark/examples/textlines/TextLinesColumnarReader.java)
  closes the previous batch when Spark asks for the next one, and does not refill vectors that
  a consumer may still read. Arrow buffers are reference counted, so a consumer that needs them
  longer keeps its own reference.
- **Do not close the allocator with the reader.** Spark 4.2 and later close a reader as soon as
  its input ends (and Spark 4.1+ between grouped partitions), while a consumer may still hold the
  buffers of its last batches, as plugin versions before 26.12 do. Closing the Arrow allocator then
  fails with `Memory was leaked by query`. The reader allocates from one allocator that is never
  closed; each buffer is freed when its last reference is released.
- **Keep Arrow buffers small.** With Spark 3.5, Arrow's Netty pool uses 4 MiB chunks; buffers
  larger than 4 MiB are allocated outside the pool and buffers of 4 MiB allocate a fresh chunk,
  zero-filled on every allocation. The default batch limits (`2m` and `131072` rows) keep buffers,
  including `BigIntVector`'s combined data and validity buffer, at or below 2 MiB unless a single
  line exceeds 2 MiB. For smaller row limits, the reader initially requests at most 16 bytes per
  row for each of `line` and `bytes`. This is a sizing estimate, not a line length limit: `setSafe`
  grows the vectors as needed. A source that needs larger buffers can use an Arrow
  `AllocationManager` that allocates with `malloc` instead.
- **Use the Hadoop settings of the session and the read.** Like Spark's file sources,
  [TextLinesScan](src/main/java/com/nvidia/spark/examples/textlines/TextLinesScan.java) starts
  from `sessionState().newHadoopConf()`, which includes settings made with `spark.conf.set`, and
  adds the options of the read, such as file system credentials.
- **Pack small files.** A partition per small file gives many short tasks, and small GPU batches.
- **Prune columns.** `SupportsPushDownRequiredColumns` lets the reader fill only the columns that
  the query reads. A query that reads no columns, such as `count()`, still gets batches with the
  row count.
- **Declare columnar support on the scan and plan the input once.** Overriding
  `columnarSupportMode()` to `SUPPORTED` keeps empty inputs on the columnar path and avoids listing
  files just to check columnar support; [TextLinesScan](src/main/java/com/nvidia/spark/examples/textlines/TextLinesScan.java)
  also caches `planInputPartitions` and `createReaderFactory` and implements `equals`/`hashCode`
  for scan reuse.
