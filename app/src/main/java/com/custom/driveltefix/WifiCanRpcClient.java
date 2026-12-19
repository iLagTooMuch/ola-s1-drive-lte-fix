package com.custom.driveltefix;

import android.util.Base64;
import com.google.protobuf.CodedInputStream;
import com.google.protobuf.CodedOutputStream;
import com.google.protobuf.WireFormat;
import io.grpc.CallOptions;
import io.grpc.ManagedChannel;
import io.grpc.MethodDescriptor;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.okhttp.OkHttpChannelBuilder;
import io.grpc.stub.ClientCalls;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Minimal gRPC client for MoveOS diagnostics_server (/wifican.WifiCanRpc/ExecuteADBCommand).
 */
public final class WifiCanRpcClient {

    public static final int DEFAULT_PORT = 50005;
    public static final int RESP_NONE = 0;
    public static final int RESP_SUCCESS = 1;
    public static final int RESP_FAIL = 2;

    private static final String[] LOCAL_HOSTS = {"127.0.0.1", "::1"};

    public static final class RpcResponse {
        public final String host;
        public final int status;
        public final String statusMsg;

        public RpcResponse(String host, int status, String statusMsg) {
            this.host = host;
            this.status = status;
            this.statusMsg = statusMsg == null ? "" : statusMsg;
        }
    }

    private static final class RawResponse {
        final int status;
        final String statusMsg;

        RawResponse(int status, String statusMsg) {
            this.status = status;
            this.statusMsg = statusMsg;
        }
    }

    private static final MethodDescriptor.Marshaller<String> COMMAND_MARSHALLER =
            new MethodDescriptor.Marshaller<String>() {
                @Override
                public InputStream stream(String cmdMsg) {
                    ByteArrayOutputStream baos = new ByteArrayOutputStream();
                    CodedOutputStream out = CodedOutputStream.newInstance(baos);
                    try {
                        if (cmdMsg != null && !cmdMsg.isEmpty()) {
                            out.writeString(1, cmdMsg);
                        }
                        out.flush();
                    } catch (IOException e) {
                        throw new RuntimeException("Failed to serialize wifican.Command", e);
                    }
                    return new ByteArrayInputStream(baos.toByteArray());
                }

                @Override
                public String parse(InputStream stream) {
                    throw new UnsupportedOperationException("Request parser unused on client");
                }
            };

    private static final MethodDescriptor.Marshaller<RawResponse> RESPONSE_MARSHALLER =
            new MethodDescriptor.Marshaller<RawResponse>() {
                @Override
                public InputStream stream(RawResponse value) {
                    throw new UnsupportedOperationException("Response serializer unused on client");
                }

                @Override
                public RawResponse parse(InputStream stream) {
                    int status = RESP_NONE;
                    String statusMsg = "";
                    try {
                        CodedInputStream in = CodedInputStream.newInstance(stream);
                        while (!in.isAtEnd()) {
                            int tag = in.readTag();
                            if (tag == 0) {
                                break;
                            }
                            int fieldNumber = WireFormat.getTagFieldNumber(tag);
                            if (fieldNumber == 1) {
                                status = in.readEnum();
                            } else if (fieldNumber == 2) {
                                statusMsg = in.readStringRequireUtf8();
                            } else {
                                in.skipField(tag);
                            }
                        }
                    } catch (IOException e) {
                        throw new RuntimeException("Failed to parse wifican.Response", e);
                    }
                    return new RawResponse(status, statusMsg);
                }
            };

    private static final MethodDescriptor<String, RawResponse> EXECUTE_ADB_COMMAND_METHOD =
            MethodDescriptor.<String, RawResponse>newBuilder()
                    .setType(MethodDescriptor.MethodType.UNARY)
                    .setFullMethodName(MethodDescriptor.generateFullMethodName(
                            "wifican.WifiCanRpc", "ExecuteADBCommand"))
                    .setSampledToLocalTracing(true)
                    .setRequestMarshaller(COMMAND_MARSHALLER)
                    .setResponseMarshaller(RESPONSE_MARSHALLER)
                    .build();

    /**
     * Encodes a multi-line POSIX shell script into a space-free sh -c wrapper using ${IFS},
     * matching diagnostics_server's whitespace-splitting ExecuteADBCommand behavior.
     */
    public RpcResponse executeShellScript(String script, long timeoutSeconds) throws IOException {
        byte[] scriptBytes = script.getBytes(StandardCharsets.UTF_8);
        String b64 = Base64.encodeToString(scriptBytes, Base64.NO_WRAP);
        String cmdMsg = "sh -c echo${IFS}" + b64
                + "|base64${IFS}-d>/data/local/tmp/dlf.sh&&sh${IFS}/data/local/tmp/dlf.sh";

        List<String> hostErrors = new ArrayList<>();
        for (String host : LOCAL_HOSTS) {
            ManagedChannel channel = null;
            try {
                channel = OkHttpChannelBuilder.forAddress(host, DEFAULT_PORT)
                        .usePlaintext()
                        .maxInboundMessageSize(16 * 1024 * 1024)
                        .build();

                RawResponse raw = ClientCalls.blockingUnaryCall(
                        channel,
                        EXECUTE_ADB_COMMAND_METHOD,
                        CallOptions.DEFAULT.withDeadlineAfter(timeoutSeconds, TimeUnit.SECONDS),
                        cmdMsg);
                return new RpcResponse(host, raw.status, raw.statusMsg);
            } catch (StatusRuntimeException e) {
                Status st = e.getStatus();
                String detail = st.getDescription() != null ? st.getDescription() : "";
                if (st.getCause() != null) {
                    detail = detail.isEmpty()
                            ? String.valueOf(st.getCause())
                            : detail + " (" + st.getCause() + ")";
                }
                hostErrors.add(host + ":" + DEFAULT_PORT + " -> " + st.getCode()
                        + (detail.isEmpty() ? "" : ": " + detail));
                if (st.getCode() != Status.Code.UNAVAILABLE
                        && st.getCode() != Status.Code.DEADLINE_EXCEEDED) {
                    break;
                }
            } finally {
                if (channel != null) {
                    channel.shutdownNow();
                    try {
                        channel.awaitTermination(1, TimeUnit.SECONDS);
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
        }
        throw new IOException("gRPC ExecuteADBCommand failed:\n" + String.join("\n", hostErrors));
    }
}
