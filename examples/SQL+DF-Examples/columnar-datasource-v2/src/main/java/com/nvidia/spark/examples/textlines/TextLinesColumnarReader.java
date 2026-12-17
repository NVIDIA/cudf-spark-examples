/*
 * Copyright (c) 2026, NVIDIA CORPORATION.
 *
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

package com.nvidia.spark.examples.textlines;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.memory.RootAllocator;
import org.apache.arrow.vector.BigIntVector;
import org.apache.arrow.vector.FieldVector;
import org.apache.arrow.vector.VarBinaryVector;
import org.apache.arrow.vector.VarCharVector;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.fs.Path;
import org.apache.hadoop.io.LongWritable;
import org.apache.hadoop.io.Text;
import org.apache.hadoop.mapred.FileSplit;
import org.apache.hadoop.mapred.JobConf;
import org.apache.hadoop.mapred.RecordReader;
import org.apache.hadoop.mapred.Reporter;
import org.apache.hadoop.mapred.TextInputFormat;
import org.apache.spark.sql.connector.read.PartitionReader;
import org.apache.spark.sql.types.StructType;
import org.apache.spark.sql.vectorized.ArrowColumnVector;
import org.apache.spark.sql.vectorized.ColumnVector;
import org.apache.spark.sql.vectorized.ColumnarBatch;

/**
 * Reads the lines of the splits of one partition into Arrow-backed columnar batches.
 *
 * Each batch gets new vectors, and the previous batch is closed when Spark asks for the next one,
 * so a consumer never sees its buffers change. A line larger than {@code maxBatchBytes} gets
 * a batch of its own.
 */
final class TextLinesColumnarReader implements PartitionReader<ColumnarBatch> {
  // Shared and never closed. Spark 4.2 and later close a reader as soon as its input ends (and
  // Spark 4.1+ between grouped partitions), while a consumer may still hold references to the
  // buffers of its last batches; closing the allocator then would fail with a memory leak error.
  // Arrow frees each buffer when its last reference is released.
  private static final BufferAllocator ALLOCATOR = new RootAllocator();

  private final JobConf job;
  private final TextInputFormat format = new TextInputFormat();
  private final TextSplitPartition partition;
  private final String[] columns;
  private final int maxBatchRows;
  private final long maxBatchBytes;
  private final LongWritable offset = new LongWritable();
  private final Text line = new Text();
  private int nextSplit;
  private RecordReader<LongWritable, Text> lines;
  // A line read past the end of the previous batch
  private boolean pending;
  private ColumnarBatch batch;

  TextLinesColumnarReader(Configuration conf, TextSplitPartition partition, StructType required,
      int maxBatchRows, long maxBatchBytes) {
    this.job = new JobConf(conf);
    format.configure(job);
    this.partition = partition;
    this.columns = required.fieldNames();
    this.maxBatchRows = maxBatchRows;
    this.maxBatchBytes = maxBatchBytes;
  }

  // Moves to the next line, opening the next split when the current one ends.
  private boolean nextLine() throws IOException {
    while (true) {
      if (lines != null && lines.next(offset, line)) {
        return true;
      }
      if (lines != null) {
        lines.close();
        lines = null;
      }
      if (nextSplit == partition.paths.length) {
        return false;
      }
      FileSplit split = new FileSplit(new Path(partition.paths[nextSplit]),
          partition.starts[nextSplit], partition.lengths[nextSplit], new String[0]);
      nextSplit++;
      // Unlike mapreduce, mapred updates the offset after skipping long lines.
      lines = format.getRecordReader(split, job, Reporter.NULL);
    }
  }

  @Override
  public boolean next() throws IOException {
    closeBatch();
    if (!pending && !nextLine()) {
      return false;
    }
    pending = false;
    List<FieldVector> vectors = new ArrayList<>();
    try {
      for (String name : columns) {
        vectors.add(newVector(name));
      }
      int rows = 0;
      long bytes = 0;
      do {
        if (rows > 0 && (rows == maxBatchRows || bytes + line.getLength() > maxBatchBytes)) {
          pending = true;
          break;
        }
        append(vectors, rows, offset, line);
        rows++;
        bytes += line.getLength();
      } while (nextLine());
      ColumnVector[] result = new ColumnVector[vectors.size()];
      for (int i = 0; i < result.length; i++) {
        vectors.get(i).setValueCount(rows);
        result[i] = new ArrowColumnVector(vectors.get(i));
      }
      // A query that reads no columns, such as count(*), still gets the row count.
      batch = new ColumnarBatch(result, rows);
      return true;
    } catch (Throwable t) {
      vectors.forEach(FieldVector::close);
      throw t;
    }
  }

  private FieldVector newVector(String name) {
    int initialRows = Math.min(maxBatchRows, 1 << 12);
    // Consumers may retain whole buffers. Start with 16 bytes per row (2 MiB at the
    // default row limit) so small batches don't reserve the full byte limit.
    long initialBytes = Math.min(maxBatchBytes, 16L * maxBatchRows);
    switch (name) {
      case TextLinesSource.OFFSET: {
        BigIntVector v = new BigIntVector(name, ALLOCATOR);
        v.allocateNew(initialRows);
        return v;
      }
      case TextLinesSource.LINE: {
        VarCharVector v = new VarCharVector(name, ALLOCATOR);
        v.allocateNew(initialBytes, initialRows);
        return v;
      }
      case TextLinesSource.BYTES: {
        VarBinaryVector v = new VarBinaryVector(name, ALLOCATOR);
        v.allocateNew(initialBytes, initialRows);
        return v;
      }
      default:
        throw new IllegalArgumentException("Unknown column " + name);
    }
  }

  // setSafe grows a vector when it is full.
  private static void append(List<FieldVector> vectors, int row, LongWritable offset, Text line) {
    for (FieldVector v : vectors) {
      if (v instanceof BigIntVector) {
        ((BigIntVector) v).setSafe(row, offset.get());
      } else if (v instanceof VarCharVector) {
        ((VarCharVector) v).setSafe(row, line.getBytes(), 0, line.getLength());
      } else {
        ((VarBinaryVector) v).setSafe(row, line.getBytes(), 0, line.getLength());
      }
    }
  }

  @Override
  public ColumnarBatch get() {
    return batch;
  }

  private void closeBatch() {
    if (batch != null) {
      batch.close();
      batch = null;
    }
  }

  @Override
  public void close() throws IOException {
    try {
      closeBatch();
    } finally {
      if (lines != null) {
        lines.close();
        lines = null;
      }
    }
  }
}
