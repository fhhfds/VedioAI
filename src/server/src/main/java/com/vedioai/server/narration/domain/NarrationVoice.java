package com.vedioai.server.narration.domain;

public final class NarrationVoice {

    private NarrationVoice() {
    }

    public static String providerVoice(String preset, String model) {
        String name = switch (preset) {
            case "tech" -> "benjamin";
            case "film" -> "charles";
            default -> "alex";
        };
        return model + ":" + name;
    }
}