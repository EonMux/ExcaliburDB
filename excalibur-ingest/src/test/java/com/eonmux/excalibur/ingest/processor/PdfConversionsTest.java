package com.eonmux.excalibur.ingest.processor;

import com.eonmux.excalibur.ingest.source.FetchedDocument;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("Sharing PDF conversions between readers")
class PdfConversionsTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    private static FetchedDocument pdf(String id) {
        return new FetchedDocument(id, ("%PDF-1.7 " + id).getBytes(StandardCharsets.UTF_8),
            "application/pdf");
    }

    private static PdfConversions.Conversion contended() {
        return (document, deadline) -> {
            throw new PdfConversions.Contended("ran out of time beside another conversion: "
                + document.getDocumentId());
        };
    }

    @Test
    @DisplayName("retries a deadline missed alongside others, and does not remember it")
    void contendedTimeoutIsRetried() throws Exception {
        PdfConversions conversions = new PdfConversions(TIMEOUT, 2);
        FetchedDocument document = pdf("a.pdf");
        AtomicInteger attempts = new AtomicInteger();

        assertThatThrownBy(() -> conversions.convert(document, (d, deadline) -> {
            attempts.incrementAndGet();
            throw new PdfConversions.Contended("late");
        })).isInstanceOf(PdfConversionException.class)
            .hasMessageContaining("converter to itself");

        DocumentDecoder.Decoded decoded = conversions.convert(document, (d, deadline) -> {
            attempts.incrementAndGet();
            return DocumentDecoder.Decoded.text("read at last");
        });

        assertThat(decoded.text()).isEqualTo("read at last");
        assertThat(attempts).hasValue(2);
    }

    @Test
    @DisplayName("runs the retry alone: no other conversion starts until it is done")
    void retryRunsAlone() throws Exception {
        PdfConversions conversions = new PdfConversions(TIMEOUT, 2);
        FetchedDocument slow = pdf("slow.pdf");
        assertThatThrownBy(() -> conversions.convert(slow, contended()))
            .isInstanceOf(PdfConversionException.class);

        CountDownLatch retryRunning = new CountDownLatch(1);
        CountDownLatch finishRetry = new CountDownLatch(1);
        CompletableFuture<DocumentDecoder.Decoded> retry = CompletableFuture.supplyAsync(() ->
            convertQuietly(conversions, slow, (d, deadline) -> {
                retryRunning.countDown();
                finishRetry.await();
                return DocumentDecoder.Decoded.text("slow, but done");
            }));
        assertThat(retryRunning.await(10, TimeUnit.SECONDS)).isTrue();

        CountDownLatch otherStarted = new CountDownLatch(1);
        CompletableFuture<DocumentDecoder.Decoded> other = CompletableFuture.supplyAsync(() ->
            convertQuietly(conversions, pdf("other.pdf"), (d, deadline) -> {
                otherStarted.countDown();
                return DocumentDecoder.Decoded.text("other");
            }));

        assertThat(otherStarted.await(300, TimeUnit.MILLISECONDS))
            .as("a second slot is free, but the retry holds every slot")
            .isFalse();
        finishRetry.countDown();
        assertThat(retry.get(10, TimeUnit.SECONDS).text()).isEqualTo("slow, but done");
        assertThat(other.get(10, TimeUnit.SECONDS).text()).isEqualTo("other");
    }

    @Test
    @DisplayName("remembers a deadline missed by the attempt that ran alone")
    void timeoutAloneIsRemembered() throws Exception {
        PdfConversions conversions = new PdfConversions(TIMEOUT, 2);
        FetchedDocument document = pdf("huge.pdf");
        AtomicInteger attempts = new AtomicInteger();
        PdfConversions.Conversion alwaysLate = (d, deadline) -> {
            attempts.incrementAndGet();
            throw new PdfConversions.Contended("late again");
        };

        assertThatThrownBy(() -> conversions.convert(document, alwaysLate))
            .isInstanceOf(PdfConversionException.class);
        assertThatThrownBy(() -> conversions.convert(document, alwaysLate))
            .isInstanceOf(PdfConversionException.class)
            .hasMessageContaining("late again");
        assertThatThrownBy(() -> conversions.convert(document, alwaysLate))
            .isInstanceOf(PdfConversionException.class)
            .hasMessageContaining("Not converting huge.pdf again");

        assertThat(attempts).as("the third crawl is answered from memory").hasValue(2);
    }

    @Test
    @DisplayName("a retry that succeeds clears the mark: a later contended miss is retried again")
    void successClearsTheMark() throws Exception {
        PdfConversions conversions = new PdfConversions(TIMEOUT, 2);
        FetchedDocument document = pdf("sometimes.pdf");
        AtomicInteger attempts = new AtomicInteger();

        assertThatThrownBy(() -> conversions.convert(document, contended()))
            .isInstanceOf(PdfConversionException.class);
        // An empty text is remembered as an outcome, so this success carries text.
        conversions.convert(document, (d, deadline) -> DocumentDecoder.Decoded.text("ok"));
        assertThatThrownBy(() -> conversions.convert(document, (d, deadline) -> {
            attempts.incrementAndGet();
            throw new PdfConversions.Contended("late once more");
        })).isInstanceOf(PdfConversionException.class)
            .hasMessageContaining("converter to itself");

        assertThat(attempts).hasValue(1);
    }

    private static DocumentDecoder.Decoded convertQuietly(PdfConversions conversions,
            FetchedDocument document, PdfConversions.Conversion conversion) {
        try {
            return conversions.convert(document, conversion);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
