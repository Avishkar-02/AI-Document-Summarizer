package com.avs.summarizer.service;

import com.avs.summarizer.exception.PdfExtractionException;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;

/**
 * Pulls raw text out of an uploaded PDF, before anything is sent to the LLM.
 *
 * WHY THIS IS A SEPARATE SERVICE, NOT INLINE IN THE CONTROLLER: the LLM call itself only
 * ever understands text -- "handle a PDF" is entirely a preprocessing concern that has
 * nothing to do with Spring AI or Groq. Keeping it isolated means SummarizationService and
 * the controller don't need to know or care whether the text originally came from a raw
 * request body or a parsed PDF; they just receive a String either way.
 */
@Service
public class PdfExtractionService {

    /**
     * @throws PdfExtractionException if the file can't be parsed at all (corrupt/encrypted),
     *                                 or parses successfully but yields no usable text -- the
     *                                 latter is the common "scanned image PDF with no text
     *                                 layer" case, which PDFBox will not raise an error for on
     *                                 its own; we have to check for it explicitly.
     */
    public String extractText(MultipartFile file) {
        if (file.isEmpty()) {
            throw new PdfExtractionException("Uploaded file is empty.");
        }

        try (PDDocument document = Loader.loadPDF(file.getBytes())) {
            if (document.isEncrypted()) {
                throw new PdfExtractionException("Uploaded PDF is password-protected and cannot be read.");
            }

            String text = new PDFTextStripper().getText(document);

            // A "successfully parsed" PDF with a blank/near-blank text layer almost always
            // means it's a scanned image with no embedded text -- PDFBox has no OCR
            // capability, so this is a hard boundary of this v1 rather than a bug.
            // Flagging it as a clear 422 is far more useful to the caller than silently
            // sending an empty prompt to the LLM and getting back a meaningless summary.
            if (text == null || text.isBlank()) {
                throw new PdfExtractionException(
                        "No extractable text found in PDF. This usually means the PDF is a " +
                        "scanned image without a text layer -- OCR would be required, which " +
                        "this service does not currently perform."
                );
            }

            return text;

        } catch (PdfExtractionException e) {
            throw e; // already the right type -- don't re-wrap
        } catch (IOException e) {
            throw new PdfExtractionException("Failed to read/parse the uploaded PDF.", e);
        }
    }
}
