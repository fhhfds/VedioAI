package com.vedioai.server.media.controller;

import java.io.IOException;
import java.io.InputStream;

import com.vedioai.server.auth.security.SessionGuardRecord;
import com.vedioai.server.auth.security.SessionGuardService;
import com.vedioai.server.common.api.ApiResponse;
import com.vedioai.server.common.identity.CurrentActor;
import com.vedioai.server.common.identity.CurrentActorProvider;
import com.vedioai.server.common.web.TraceIdFilter;
import com.vedioai.server.media.domain.PlaybackAsset;
import com.vedioai.server.media.dto.PlaybackTicketView;
import com.vedioai.server.media.exception.MediaApiException;
import com.vedioai.server.media.exception.RangeNotSatisfiableException;
import com.vedioai.server.media.service.MediaPlaybackService;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.constraints.Size;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

@Validated
@RestController
@RequestMapping("/api/media")
public class MediaPlaybackController {

    private final MediaPlaybackService playbackService;
    private final CurrentActorProvider currentActorProvider;

    public MediaPlaybackController(
            MediaPlaybackService playbackService,
            CurrentActorProvider currentActorProvider) {

        this.playbackService = playbackService;
        this.currentActorProvider = currentActorProvider;
    }

    @GetMapping("/{mediaId}/playback")
    public ApiResponse<PlaybackTicketView> playback(
            @PathVariable
            @Size(min = 1, max = 128)
            String mediaId,
            HttpServletRequest request,
            HttpServletResponse response) {

        response.setHeader("Cache-Control", "no-store");
        CurrentActor actor = currentActorProvider.requireCurrentActor();
        SessionGuardRecord guard = (SessionGuardRecord) request.getAttribute(
                SessionGuardService.GUARD_ATTRIBUTE);
        if (guard == null) {
            throw new MediaApiException(
                    HttpStatus.UNAUTHORIZED, "SESSION_EXPIRED", "登录已失效");
        }
        return new ApiResponse<>(
                playbackService.issue(actor, mediaId, guard),
                TraceIdFilter.traceId(request));
    }

    @RequestMapping(
            value = "/{mediaId}/content",
            method = {org.springframework.web.bind.annotation.RequestMethod.GET,
                    org.springframework.web.bind.annotation.RequestMethod.HEAD})
    public ResponseEntity<StreamingResponseBody> content(
            @PathVariable
            @Size(min = 1, max = 128)
            String mediaId,
            @RequestParam("ticket")
            String ticket,
            HttpServletRequest request,
            HttpServletResponse response) throws IOException {

        PlaybackAsset asset = playbackService.resolve(mediaId, ticket);
        RangeSelection range;
        try {
            range = RangeSelection.parse(asset.sizeBytes(), request.getHeader("Range"));
        } catch (RangeNotSatisfiableException exception) {
            return ResponseEntity.status(HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE)
                    .header("Content-Range", "bytes */" + asset.sizeBytes())
                    .header("Cache-Control", "no-store")
                    .build();
        }

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.parseMediaType("video/mp4"));
        headers.set("Accept-Ranges", "bytes");
        headers.setCacheControl("no-store");
        headers.setContentLength(range.length());
        if (range.partial()) {
            headers.set("Content-Range",
                    "bytes " + range.offset() + "-" + (range.offset() + range.length() - 1)
                            + "/" + asset.sizeBytes());
        }

        HttpStatus status = range.partial() ? HttpStatus.PARTIAL_CONTENT : HttpStatus.OK;
        if ("HEAD".equalsIgnoreCase(request.getMethod())) {
            return ResponseEntity.status(status).headers(headers).build();
        }

        StreamingResponseBody body = output -> {
            try (InputStream input = playbackService.fileStore().openRange(
                    asset.objectKey(), range.offset(), range.length())) {
                byte[] buffer = new byte[64 * 1024];
                long remaining = range.length();
                while (remaining > 0) {
                    int read = input.read(buffer, 0, (int) Math.min(buffer.length, remaining));
                    if (read < 0) {
                        break;
                    }
                    output.write(buffer, 0, read);
                    remaining -= read;
                }
            } catch (IOException exception) {
                // Headers are already committed; the client will see a truncated stream.
                throw exception;
            }
        };
        return ResponseEntity.status(status).headers(headers).body(body);
    }

    private record RangeSelection(long offset, long length, boolean partial) {

        static RangeSelection parse(long size, String rangeHeader) {
            if (size <= 0) {
                throw new RangeNotSatisfiableException();
            }
            if (rangeHeader == null || rangeHeader.isBlank()) {
                return new RangeSelection(0, size, false);
            }
            String value = rangeHeader.trim();
            if (!value.startsWith("bytes=")) {
                throw new RangeNotSatisfiableException();
            }
            // Multiple ranges are intentionally unsupported; return the full representation.
            if (value.contains(",")) {
                return new RangeSelection(0, size, false);
            }
            String spec = value.substring("bytes=".length()).trim();
            int dash = spec.indexOf('-');
            if (dash < 0) {
                throw new RangeNotSatisfiableException();
            }
            String startText = spec.substring(0, dash).trim();
            String endText = spec.substring(dash + 1).trim();
            try {
                if (startText.isEmpty()) {
                    long suffix = Long.parseLong(endText);
                    if (suffix <= 0) {
                        throw new RangeNotSatisfiableException();
                    }
                    long offset = Math.max(0, size - suffix);
                    return new RangeSelection(offset, size - offset, true);
                }
                long start = Long.parseLong(startText);
                long end = endText.isEmpty() ? size - 1 : Long.parseLong(endText);
                if (start < 0 || start >= size || end < start) {
                    throw new RangeNotSatisfiableException();
                }
                end = Math.min(end, size - 1);
                return new RangeSelection(start, end - start + 1, true);
            } catch (NumberFormatException exception) {
                throw new RangeNotSatisfiableException();
            }
        }
    }
}