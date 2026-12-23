package com.vedioai.server.common.media;

public final class ProcessRunnerTestHelper {

    private ProcessRunnerTestHelper() {
    }

    public static void main(String[] args) throws Exception {
        String mode = args.length > 0 ? args[0] : "";
        switch (mode) {
            case "stderr" -> {
                int bytes = Integer.parseInt(args[1]);
                String marker = args[2];
                StringBuilder payload = new StringBuilder(bytes + marker.length());
                payload.append("A".repeat(bytes)).append(marker);
                System.err.print(payload);
                System.err.flush();
            }
            case "sleep" -> Thread.sleep(Long.parseLong(args[1]));
            default -> throw new IllegalArgumentException("unknown mode: " + mode);
        }
    }
}