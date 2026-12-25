package dev.difme.core.cmd.device;

import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import java.util.List;
import java.util.Map;
import org.eclipse.microprofile.rest.client.inject.RegisterRestClient;

/** The merge engine next to this process (services/hub/wallet-replica): automerge has no Java of its own. It keeps nothing. */
@RegisterRestClient(configKey = "wallet-replica")
@Path("/v1/replicate")
public interface WalletReplicaClient {
    /** @param doc null when the account has no document yet */
    record Request(String wallet_id, String currency, byte[] doc, String device, byte[] changes, List<String> heads,
                   Map<String, Long> grants, long balance) {}

    /** @param given_back per phone, the rights it has given back in all */
    record Answer(byte[] doc, byte[] changes, boolean complete, List<String> heads, Map<String, Long> given_back) {}

    /** 422: the phone changed something that is not its own. */
    @POST
    Answer replicate(Request request);
}
