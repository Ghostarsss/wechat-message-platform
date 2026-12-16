package com.wxplatform.media;

import com.wxplatform.collector.WercClient;
import com.wxplatform.config.WercProperties;
import com.wxplatform.message.WxMessageMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Background transcription using WeChatBot's local offline ASR engine. */
@Service
public class VoiceTranscriptionService {
    private static final Logger log = LoggerFactory.getLogger(VoiceTranscriptionService.class);
    private final WercClient wercClient;
    private final WercProperties properties;
    private final WxMessageMapper messageMapper;
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "voice-transcription");
        t.setDaemon(true);
        return t;
    });

    public VoiceTranscriptionService(WercClient wercClient, WercProperties properties,
                                     WxMessageMapper messageMapper) {
        this.wercClient = wercClient;
        this.properties = properties;
        this.messageMapper = messageMapper;
    }

    public void transcribeAsync(long position) {
        if (!properties.isEnabled() || !properties.isConfigured()
                || !properties.getMedia().isDownloadEnabled()) return;
        executor.submit(() -> {
            try {
                String transcript = wercClient.transcribeReceivedVoice(position).block();
                if (transcript == null || transcript.isBlank()) {
                    log.warn("voice transcription returned empty text position={}", position);
                    return;
                }
                messageMapper.updateVoiceTranscript(properties.getAccountId(), position, transcript);
                log.info("voice transcription saved position={} chars={}", position, transcript.length());
            } catch (RuntimeException e) {
                // ASR is an optional enrichment. Never roll back message or audio persistence.
                log.warn("voice transcription failed position={}: {}", position, e.getMessage());
            }
        });
    }
}
