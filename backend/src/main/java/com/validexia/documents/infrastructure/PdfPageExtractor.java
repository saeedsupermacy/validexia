package com.validexia.documents.infrastructure;

import com.validexia.documents.application.DocumentData.ExtractedPage;
import com.validexia.documents.application.DocumentStorageProperties;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.io.MemoryUsageSetting;
import org.apache.pdfbox.io.RandomAccessStreamCache.StreamCacheCreateFunction;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException;
import org.apache.pdfbox.text.PDFTextStripper;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Extracts one text record per PDF page with Apache PDFBox 3.x, preserving page boundaries so a
 * citation can be pinned to the page it came from.
 *
 * <p><b>Bounded untrusted parsing (M3.52, finding F-04).</b> Uploaded PDFs are attacker-controlled
 * input to a native-format parser, so every dimension of the work is capped before or during the
 * parse:
 *
 * <ul>
 *   <li>input bytes are rejected above {@code validexia.documents.max-file-size-bytes} before the
 *       parser sees them (defence in depth behind the upload ceiling);
 *   <li>the declared page count is checked against {@code validexia.documents.max-page-count}
 *       before the page list is allocated or any per-page extraction begins — a small file can
 *       claim a very large {@code /Count};
 *   <li>PDFBox stream buffering is capped by {@link MemoryUsageSetting#setupMixed(long, long)}: at
 *       most {@link #MAX_MAIN_MEMORY_BYTES} heap, spilling to at most {@link #MAX_STORAGE_BYTES}
 *       scratch space, so a decompression bomb exhausts its own budget, not the process heap;
 *   <li>extracted text is capped per page ({@link #MAX_PAGE_TEXT_CHARS}) and in total ({@link
 *       #MAX_TOTAL_TEXT_CHARS}) so a text bomb cannot flood memory or the database;
 *   <li>the whole parse runs on a bounded worker pool with at most {@link #MAX_CONCURRENT_PARSES}
 *       parses in flight and a hard {@link #PARSE_TIMEOUT} deadline; on timeout the worker is
 *       interrupted and the caller fails the document instead of waiting forever. The concurrency
 *       slot is released only when the worker actually finishes, so a parser thread that ignores
 *       interruption still counts against the bound;
 *   <li>no document action is ever executed: extraction reads the text layer only, annotations,
 *       JavaScript, embedded files and external references are never followed or fetched.
 * </ul>
 *
 * <p><b>Honest residual risk.</b> This is bounded in-process parsing, not sandbox isolation: a
 * PDFBox memory-safety bug still executes in the API process, and a thread that ignores
 * interruption can linger past the deadline (holding its slot, not the request). Worker-process
 * isolation remains the pre-real-documents hardening step; see {@code
 * docs/security/M3.52-pdf-ci-hardening.md}.
 *
 * <p>Encrypted documents are handled gracefully: a PDF that carries only an empty user password
 * (the common "restricted permissions" case) is decrypted and read; a PDF protected by a real
 * password cannot be read and raises {@link DocumentExtractionException}, which the service turns
 * into a {@code Failed} document rather than a failed request. Blank or image-only pages extract to
 * the empty string and are still persisted, so page numbers stay aligned with the document.
 *
 * <p>Extracted text is untrusted content (D8): it is stored and hashed, never interpreted.
 */
@Component
public class PdfPageExtractor {

  /** Heap budget for parsing one document; larger documents spill to scratch space. */
  static final long MAX_MAIN_MEMORY_BYTES = 8L * 1024 * 1024;

  /** Scratch-space budget for parsing one document. */
  static final long MAX_STORAGE_BYTES = 64L * 1024 * 1024;

  /** Hard deadline for one parse, queue wait included. */
  static final Duration PARSE_TIMEOUT = Duration.ofSeconds(30);

  /** Maximum parses in flight; excess uploads wait within their own deadline, then fail. */
  static final int MAX_CONCURRENT_PARSES = 2;

  /** Extracted-text ceiling for a single page. */
  static final int MAX_PAGE_TEXT_CHARS = 1_000_000;

  /** Extracted-text ceiling for a whole document. */
  static final int MAX_TOTAL_TEXT_CHARS = 20_000_000;

  private final DocumentStorageProperties properties;
  private final Duration parseTimeout;
  private final Semaphore parseSlots;
  private final ExecutorService parsePool;
  private final @Nullable Callable<List<ExtractedPage>> parserPrototype;

  @Autowired
  public PdfPageExtractor(DocumentStorageProperties properties) {
    this(properties, PARSE_TIMEOUT, MAX_CONCURRENT_PARSES, null);
  }

  /**
   * Test seam: a substitute parser lets timeout/concurrency behaviour be proven deterministically
   * without crafting a pathological PDF. Production always passes {@code null} and parses for real.
   */
  public PdfPageExtractor(
      DocumentStorageProperties properties,
      Duration parseTimeout,
      int maxConcurrentParses,
      @Nullable Callable<List<ExtractedPage>> parserOverride) {
    this.properties = properties;
    this.parseTimeout = parseTimeout;
    this.parseSlots = new Semaphore(maxConcurrentParses);
    this.parsePool =
        Executors.newCachedThreadPool(
            new ThreadFactory() {
              private final AtomicInteger sequence = new AtomicInteger();

              @Override
              public Thread newThread(Runnable runnable) {
                Thread thread = new Thread(runnable, "pdf-parse-" + sequence.incrementAndGet());
                // Daemon: a wedged parser must never block JVM shutdown.
                thread.setDaemon(true);
                return thread;
              }
            });
    this.parserPrototype = parserOverride;
  }

  /** Raised when a PDF cannot be opened or its text extracted. */
  public static final class DocumentExtractionException extends RuntimeException {

    public DocumentExtractionException(String message, @Nullable Throwable cause) {
      super(message, cause);
    }
  }

  /** Returns one record per page, in page order, within the parse deadline. */
  public List<ExtractedPage> extract(byte[] pdfBytes) {
    if (pdfBytes.length > properties.maxFileSizeBytes()) {
      throw new DocumentExtractionException(
          "PDF is "
              + pdfBytes.length
              + " bytes, above the limit of "
              + properties.maxFileSizeBytes(),
          null);
    }
    long deadlineNanos = System.nanoTime() + parseTimeout.toNanos();
    Future<List<ExtractedPage>> future =
        parsePool.submit(
            () -> {
              // The slot is held until the worker truly finishes, even if the caller has
              // already timed out: an interruption-ignoring parse still counts as in flight.
              if (!parseSlots.tryAcquire(
                  Math.max(0, deadlineNanos - System.nanoTime()), TimeUnit.NANOSECONDS)) {
                throw new DocumentExtractionException(
                    "PDF parse queue is full; extraction timed out", null);
              }
              try {
                return parserPrototype != null ? parserPrototype.call() : parse(pdfBytes);
              } finally {
                parseSlots.release();
              }
            });
    try {
      long remaining = deadlineNanos - System.nanoTime();
      return future.get(Math.max(0, remaining), TimeUnit.NANOSECONDS);
    } catch (TimeoutException e) {
      future.cancel(true);
      throw new DocumentExtractionException(
          "PDF extraction timed out after " + parseTimeout.toSeconds() + "s", e);
    } catch (InterruptedException e) {
      future.cancel(true);
      Thread.currentThread().interrupt();
      throw new DocumentExtractionException("PDF extraction interrupted", e);
    } catch (ExecutionException e) {
      if (e.getCause() instanceof DocumentExtractionException extraction) {
        throw extraction;
      }
      throw new DocumentExtractionException("PDF text extraction failed", e.getCause());
    }
  }

  /** The real bounded parse. Runs on a parse-pool thread under the caller's deadline. */
  private List<ExtractedPage> parse(byte[] pdfBytes) {
    try (PDDocument document = open(pdfBytes)) {
      int pageCount = document.getNumberOfPages();
      if (pageCount > properties.maxPageCount()) {
        throw new DocumentExtractionException(
            "PDF declares " + pageCount + " pages, above the limit of " + properties.maxPageCount(),
            null);
      }
      PDFTextStripper stripper = new PDFTextStripper();
      stripper.setSortByPosition(true);
      List<ExtractedPage> pages = new ArrayList<>(Math.max(pageCount, 0));
      long totalChars = 0;
      for (int number = 1; number <= pageCount; number++) {
        if (Thread.currentThread().isInterrupted()) {
          throw new DocumentExtractionException("PDF extraction interrupted", null);
        }
        stripper.setStartPage(number);
        stripper.setEndPage(number);
        String text = stripper.getText(document);
        String pageText = text == null ? "" : text;
        if (pageText.length() > MAX_PAGE_TEXT_CHARS) {
          throw new DocumentExtractionException(
              "PDF page " + number + " text exceeds the limit of " + MAX_PAGE_TEXT_CHARS, null);
        }
        totalChars += pageText.length();
        if (totalChars > MAX_TOTAL_TEXT_CHARS) {
          throw new DocumentExtractionException(
              "PDF extracted text exceeds the limit of " + MAX_TOTAL_TEXT_CHARS, null);
        }
        pages.add(new ExtractedPage(number, pageText));
      }
      return pages;
    } catch (IOException e) {
      throw new DocumentExtractionException("PDF text extraction failed", e);
    }
  }

  /**
   * Opens the document with a bounded stream cache. The empty-string password is PDFBox's
   * convention: unencrypted documents load directly and documents that only restrict permissions
   * are decrypted with the empty user password. A document protected by a real password raises
   * {@link InvalidPasswordException} (an {@link IOException}), which the caller maps to a {@code
   * Failed} document.
   */
  private PDDocument open(byte[] pdfBytes) throws IOException {
    return Loader.loadPDF(pdfBytes, "", null, null, newCache());
  }

  private static StreamCacheCreateFunction newCache() {
    return MemoryUsageSetting.setupMixed(MAX_MAIN_MEMORY_BYTES, MAX_STORAGE_BYTES).streamCache;
  }
}
