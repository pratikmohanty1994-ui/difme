package org.mifos.connector.mojaloop.transfer;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ilp.conditions.models.pdp.Transaction;
import io.camunda.zeebe.client.ZeebeClient;
import org.apache.camel.Exchange;
import org.apache.camel.LoggingLevel;
import org.apache.camel.Processor;
import org.mifos.connector.common.camel.ErrorHandlerRouteBuilder;
import org.mifos.connector.common.channel.dto.TransactionChannelRequestDTO;
import org.mifos.connector.common.mojaloop.dto.*;
import org.mifos.connector.common.mojaloop.type.TransferState;
import org.mifos.connector.common.util.ContextUtil;
import org.mifos.connector.mojaloop.camel.trace.AddTraceHeaderProcessor;
import org.mifos.connector.mojaloop.camel.trace.GetCachedTransactionIdProcessor;
import org.mifos.connector.mojaloop.ilp.Ilp;
import org.mifos.connector.mojaloop.ilp.IlpBuilder;
import org.mifos.connector.mojaloop.util.MojaloopUtil;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import java.util.HashMap;
import java.util.Map;
import static org.mifos.connector.common.mojaloop.type.MojaloopHeaders.FSPIOP_DESTINATION;
import static org.mifos.connector.common.mojaloop.type.MojaloopHeaders.FSPIOP_SOURCE;
import static org.mifos.connector.mojaloop.camel.config.CamelProperties.*;
import static org.mifos.connector.mojaloop.zeebe.ZeebeMessages.TRANSFER_MESSAGE;
import static org.mifos.connector.mojaloop.zeebe.ZeebeVariables.CHANNEL_REQUEST;
import static org.mifos.connector.mojaloop.zeebe.ZeebeVariables.ERROR_INFORMATION;
import static org.mifos.connector.mojaloop.zeebe.ZeebeVariables.SWITCH_TRANSFER_REQUEST;
import static org.mifos.connector.mojaloop.zeebe.ZeebeVariables.TRANSACTION_ID;
import static org.mifos.connector.mojaloop.zeebe.ZeebeVariables.TRANSFER_FAILED;

@Component
public class TransferRoutes extends ErrorHandlerRouteBuilder {

    @Value("${mojaloop.perf-mode}")
    private boolean mojaPerfMode;

    @Value("${mojaloop.perf-resp-delay}")
    private int mojaPerfRespDelay;

    @Value("${switch.transfers-host}")
    private String transferHost;

    @Autowired
    private IlpBuilder ilpBuilder;

    @Autowired
    private Processor pojoToString;

    @Autowired(required = false)
    private ZeebeClient zeebeClient;

    @Autowired
    private MojaloopUtil mojaloopUtil;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private AddTraceHeaderProcessor addTraceHeaderProcessor;

    @Autowired
    private GetCachedTransactionIdProcessor getCachedTransactionIdProcessor;

    @Autowired
    private TransferResponseProcessor transferResponseProcessor;

    public TransferRoutes() {
        super.configure();
    }

    @Override
    public void configure() {
        //@formatter:off
        from("rest:POST:/switch/transfers")
                .setProperty(SWITCH_TRANSFER_REQUEST, bodyAs(String.class))
                .setProperty(CLASS_TYPE, constant(TransferSwitchRequestDTO.class))
                .to("direct:body-unmarshling")
                .choice()
                    .when(e -> mojaPerfMode)
                        .wireTap("direct:send-delayed-transfer-dummy-response")
                    .endChoice()
                    .otherwise()
                        .process(exchange -> {
                            TransferSwitchRequestDTO request = exchange.getIn().getBody(TransferSwitchRequestDTO.class);
                            Ilp ilp = ilpBuilder.parse(request.getIlpPacket(), request.getCondition());

                            Map<String, Object> variables = new HashMap<>();
                            variables.put(SWITCH_TRANSFER_REQUEST, exchange.getProperty(SWITCH_TRANSFER_REQUEST));
                            String transactionId = ilp.getTransaction().getTransactionId();
                            exchange.setProperty(TRANSACTION_ID, transactionId);
                            variables.put(TRANSACTION_ID, transactionId);
                            variables.put(FSPIOP_SOURCE.headerName(), request.getPayeeFsp());
                            variables.put(FSPIOP_DESTINATION.headerName(), request.getPayerFsp());
                            variables.put(HEADER_DATE, exchange.getIn().getHeader(HEADER_DATE));
                            variables.put(HEADER_TRACEPARENT, exchange.getIn().getHeader(HEADER_TRACEPARENT));
                            if(exchange.getIn().getHeader("X-Transfer-Callback-Url")!=null) {
                                variables.put("X-Transfer-Callback-Url", exchange.getIn().getHeader("X-Transfer-Callback-Url"));
                            }
                            else {
                                variables.put("X-Transfer-Callback-Url", transferHost);
                            }

                            zeebeClient.newPublishMessageCommand()
                                    .messageName(TRANSFER_MESSAGE)
                                    .correlationKey(transactionId)
                                    .variables(variables)
                                    .send()
                                    ;
                        })
                    .endChoice()
                .end()
                .log(LoggingLevel.DEBUG, "######## SWITCH -> PAYEE - forward transfer request ${exchangeProperty."+TRANSACTION_ID+"} - STEP 2")
                .setBody(constant(null))
                .setHeader(Exchange.HTTP_RESPONSE_CODE, constant(202));
        //@formatter:on

        // DIFME (D4): the switch asks the payee for a transfer's state (FSPIOP GET /transfers/{id}): 202 now, then the
        // committed callback again (PUT /transfers/{id}), or PUT .../error 3208 when this connector has no such transfer.
        from("rest:GET:/switch/transfers/{"+TRANSACTION_ID+"}")
                .setProperty(TRANSACTION_ID, header(TRANSACTION_ID))
                .log(LoggingLevel.INFO, "######## SWITCH -> PAYEE - transfer state requested ${exchangeProperty."+TRANSACTION_ID+"}")
                .wireTap("direct:answer-transfer-state")
                .setBody(constant(null))
                .setHeader(Exchange.HTTP_RESPONSE_CODE, constant(202));

        from("direct:answer-transfer-state")
                .id("answer-transfer-state")
                .process(e -> {
                    String id = e.getProperty(TRANSACTION_ID, String.class);
                    TransferHistory.Committed c = TransferHistory.find(id);
                    e.setProperty(HOST, c != null && c.callbackHost() != null ? c.callbackHost() : transferHost);
                    if (c != null) {
                        e.getIn().setBody(objectMapper.writeValueAsString(c.response()));
                        mojaloopUtil.setTransferHeadersResponse(e, c.transaction());
                        e.setProperty(ENDPOINT, "transfers/" + id);
                    } else {
                        Map<String, Object> h = new HashMap<>();
                        Object asker = e.getIn().getHeader(FSPIOP_SOURCE.headerName()), self = e.getIn().getHeader(FSPIOP_DESTINATION.headerName());
                        h.put(FSPIOP_SOURCE.headerName(), self);
                        h.put(FSPIOP_DESTINATION.headerName(), asker);
                        h.put(HEADER_DATE, e.getIn().getHeader(HEADER_DATE));
                        h.put("Content-Type", "application/vnd.interoperability.transfers+json;version=1.0");
                        e.getIn().removeHeaders("*");
                        e.getIn().setHeaders(h);
                        e.getIn().setBody("{\"errorInformation\":{\"errorCode\":\"3208\",\"errorDescription\":\"Transfer ID not found\"}}");
                        e.setProperty(ENDPOINT, "transfers/" + id + "/error");
                    }
                })
                .log(LoggingLevel.INFO, "######## PAYEE -> SWITCH - transfer state ${exchangeProperty."+ENDPOINT+"}")
                .setHeader(Exchange.HTTP_METHOD, constant("PUT"))
                .to("direct:external-api-call");

        from("rest:PUT:/switch/transfers/{"+TRANSACTION_ID+"}")
                .setProperty(CLASS_TYPE, constant(TransferSwitchResponseDTO.class))
                .to("direct:body-unmarshling")
                .process(getCachedTransactionIdProcessor)
                .to("direct:transfers-step4");

        from("direct:transfers-step4")
                .log(LoggingLevel.DEBUG, "######## SWITCH -> PAYER - response for transfer request ${header."+TRANSACTION_ID+"} - STEP 4")
                .process(transferResponseProcessor)
                .setBody(constant(null))
                .setHeader(Exchange.HTTP_RESPONSE_CODE, constant(200));

        from("rest:PUT:/switch/transfers/{"+TRANSACTION_ID+"}/error")
                .log(LoggingLevel.ERROR, "######## SWITCH -> PAYER - transfer error ${header."+TRANSACTION_ID+"}")
                .process(getCachedTransactionIdProcessor)
                .setProperty(TRANSFER_FAILED, constant(true))
                .process(transferResponseProcessor)
                .setBody(constant(null))
                .setHeader(Exchange.HTTP_RESPONSE_CODE, constant(200));

        from("direct:send-transfer-error-to-switch")
                .id("send-transfer-error-to-switch")
                .setProperty(CLASS_TYPE, constant(TransferSwitchRequestDTO.class))
                .to("direct:body-unmarshling")
                .process(e -> {
                    TransferSwitchRequestDTO request = e.getIn().getBody(TransferSwitchRequestDTO.class);
                    mojaloopUtil.setTransferHeadersResponse(e, ilpBuilder.parse(request.getIlpPacket(), request.getCondition()).getTransaction());
                    e.getIn().setBody(e.getProperty(ERROR_INFORMATION));
                })
                .setHeader(Exchange.HTTP_METHOD, constant("PUT"))
                .setProperty(HOST, simple("{{switch.transfers-host}}"))
                .setProperty(ENDPOINT, simple("transfers/${exchangeProperty."+TRANSACTION_ID+"}/error"))
                .to("direct:external-api-call");

        from("direct:send-delayed-transfer-dummy-response")
                .delay(mojaPerfRespDelay)
                .process(e -> {
                    TransferSwitchRequestDTO transactionRequest = e.getIn().getBody(TransferSwitchRequestDTO.class);
                    Ilp ilp = ilpBuilder.parse(transactionRequest.getIlpPacket(), transactionRequest.getCondition());
                    e.setProperty(TRANSACTION_ID, ilp.getTransaction().getTransactionId());
                    e.getIn().setBody(objectMapper.writeValueAsString(transactionRequest));
                })
                .to("direct:send-transfer-to-switch");

        from("direct:send-transfer-to-switch")
                .log(LoggingLevel.DEBUG, "######## PAYEE -> SWITCH - transfer response ${exchangeProperty."+TRANSACTION_ID+"} - STEP 3")
                .setProperty(CLASS_TYPE, constant(TransferSwitchRequestDTO.class))
                .to("direct:body-unmarshling")
                .process(exchange -> {
                    TransferSwitchRequestDTO request = exchange.getIn().getBody(TransferSwitchRequestDTO.class);
                    Ilp ilp = ilpBuilder.parse(request.getIlpPacket(), request.getCondition());

                    TransferSwitchResponseDTO response = new TransferSwitchResponseDTO(
                            ilpBuilder.fulfilment(request.getIlpPacket()),   // DIFME: parse() carries no fulfilment
                            ContextUtil.parseMojaDate(exchange.getIn().getHeader(HEADER_DATE, String.class)), // there is a validation at fulfiltransfer: completedTimestamp.getTime() > now.getTime() + maxCallbackTimeLagDilation(200ms by default)
                            TransferState.COMMITTED,
                            null);

                    // DIFME (D4): kept so a later GET /transfers/{id} from the switch can be answered (TransferHistory)
                    TransferHistory.committed(exchange.getProperty(TRANSACTION_ID, String.class), response, ilp.getTransaction(),
                            exchange.getProperty(HOST, String.class));
                    exchange.getIn().setBody(response);
                    mojaloopUtil.setTransferHeadersResponse(exchange, ilp.getTransaction());
                })
                .process(pojoToString)
                .log(LoggingLevel.DEBUG, "Transfer response from payee: ${body}")
                .setHeader(Exchange.HTTP_METHOD, constant("PUT"))
                .setProperty(ENDPOINT, simple("transfers/${exchangeProperty." + TRANSACTION_ID + "}"))
                .to("direct:external-api-call");

        from("direct:send-transfer")
                .id("send-transfer")
                .log(LoggingLevel.DEBUG, "######## PAYER -> SWITCH - transfer request ${exchangeProperty."+TRANSACTION_ID+"} - STEP 1")
                .setProperty(CLASS_TYPE, constant(QuoteSwitchResponseDTO.class))
                .to("direct:body-unmarshling")
                .process(exchange -> {
                    QuoteSwitchResponseDTO quoteResponse = exchange.getIn().getBody(QuoteSwitchResponseDTO.class);
                    Ilp ilp = ilpBuilder.parse(quoteResponse.getIlpPacket(), quoteResponse.getCondition());

                    Transaction transaction = ilp.getTransaction();
                    TransferSwitchRequestDTO request = new TransferSwitchRequestDTO(
                            transaction.getTransactionId(),
                            transaction.getPayer().getPartyIdInfo().getFspId(),
                            transaction.getPayee().getPartyIdInfo().getFspId(),
                            new MoneyData(transaction.getAmount().getAmount(), transaction.getAmount().getCurrency()),
                            ilp.getPacket(),
                            ilp.getCondition(),
                            ContextUtil.parseDate(quoteResponse.getExpiration()).plusHours(1),
                            objectMapper.readValue(exchange.getProperty(CHANNEL_REQUEST, String.class), TransactionChannelRequestDTO.class).getExtensionList());
                    // DIFME (D4): remember the condition to check the payee's fulfilment at commit (FulfilmentCheck)
                    FulfilmentCheck.remember(transaction.getTransactionId(), ilp.getCondition(),
                            ContextUtil.parseDate(quoteResponse.getExpiration()).plusHours(1).atZone(java.time.ZoneId.systemDefault()).toInstant());

                    exchange.getIn().setBody(request);
                    mojaloopUtil.setTransferHeadersRequest(exchange, transaction);
                })
                .process(pojoToString)
                .process(addTraceHeaderProcessor)
                .log(LoggingLevel.DEBUG, "Transfer body: ${body}")
                .setHeader(Exchange.HTTP_METHOD, constant("POST"))
                .setProperty(HOST, simple("{{switch.transfers-host}}"))
                .setProperty(ENDPOINT, constant("/transfers"))
                .to("direct:external-api-call");
    }
}
