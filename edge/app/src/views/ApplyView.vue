<script setup lang="ts">
// Open a savings account (ADR-035 §1): share your identity from the wallet (OpenID4VP, the Aadhaar VC claims the
// account_opening purpose asks for), then the Form.io application from the account-open pack. The bank takes your
// verified name and identity from the presentation; the form never asks for an Aadhaar number.
import { ref } from "vue";
import { startAtTop } from "../scroll";
import definition from "../../../../verticals/account-open/forms/application.form.json";
import FormioForm from "../forms/FormioForm.vue";
import PresentationConsent from "../components/PresentationConsent.vue";
import type { FormioDefinition, Submission } from "../forms/formio";
import type { ApplyApi, ApplicationStatus, Documents, Presentation } from "../apply";
import type { CredentialApi, PresentationRequest } from "../credentials";

const props = defineProps<{ apply: ApplyApi; credentials: CredentialApi }>();
const emit = defineEmits<{ back: [] }>();

const form = definition as FormioDefinition;
const step = ref<"identity" | "consent" | "form" | "done">("identity");
startAtTop(step);
const asked = ref<PresentationRequest | null>(null);
/** The demo's made-up person, so nobody has to type. Every consent is left for the person to give. */
const SAMPLE: Submission = { holderName: "Priya Sharma", pan: "ABCPS1201K", dateOfBirth: "1990-01-31", mobile: "9876543210", productCode: "difme-sb-plus", path: "CAPPED_OTP_EKYC" };
const notice = ref("");
const request = ref<Presentation | null>(null);
const responseCode = ref("");
const shared = ref<{ simulated?: boolean } | null>(null);
const status = ref<ApplicationStatus | null>(null);
const busy = ref(false);
const error = ref("");

async function run(fn: () => Promise<void>) {
  error.value = "";
  busy.value = true;
  try {
    await fn();
  } catch (e) {
    error.value = e instanceof Error ? e.message : String(e);
  } finally {
    busy.value = false;
  }
}

const share = () => run(async () => {
  notice.value = "";
  request.value = await props.apply.presentation();
  asked.value = await props.credentials.openRequest(request.value.authorizationRequest);
  step.value = "consent";
});

const approve = () => run(async () => {
  const a = await props.credentials.answerRequest();
  if (!a.responseCode) throw new Error("the bank did not return to the app; start again");
  responseCode.value = a.responseCode;
  shared.value = a;
  step.value = "form";
});

const decline = () => run(async () => {
  try {
    await props.credentials.declineRequest();
  } finally {
    asked.value = null;
    step.value = "identity";
    notice.value = "Nothing was shared. The bank needs your identity to open an account.";
  }
});

const submit = (data: Submission) => run(async () => {
  const { applicationId } = await props.apply.submit(request.value!.requestId, responseCode.value, data);
  status.value = await props.apply.status(applicationId);
  step.value = "done";
});

const refresh = () => run(async () => {
  const id = status.value!.applicationId;
  if (pending.value && (await props.apply.signature(id, pending.value)).state === "signed") pending.value = "";
  status.value = await props.apply.status(id);
});

const prove = () => run(async () => {
  const id = status.value!.applicationId;
  await props.apply.sendMessage(id);
  // the bank looks for the message, then checks the PAN and the KYC registry: a few seconds
  for (let i = 0; i < 5; i++) {
    status.value = await props.apply.status(id);
    if (!["AWAITING_NUMBER", "STARTED"].includes(status.value.status)) return;
    await new Promise((r) => setTimeout(r, 1000));
  }
});

/** Where the application stands, in the customer's words. */
const STAGE: Record<string, string> = {
  STARTED: "We have your application", AWAITING_NUMBER: "Is this your number?", AWAITING_EVIDENCE: "We are checking your details",
  AWAITING_REVIEW: "A bank officer is looking", AWAITING_VCIP: "One short video call to go", AWAITING_FIRST_CREDIT: "Add your first money",
  CAPPED: "Your account is open", ACTIVE: "Your account is open", INACTIVE: "This account is not active", REJECTED: "We could not open this account",
};
const OPEN = new Set(["CAPPED", "ACTIVE"]);

const documents = ref<Documents | null>(null);
/** The transaction of a signature the eSign provider has not finished. */
const pending = ref("");

const read = () => run(async () => {
  documents.value = await props.apply.documents(status.value!.applicationId);
});

const sign = () => run(async () => {
  const id = status.value!.applicationId;
  const r = await props.apply.sign(id, documents.value!);
  pending.value = r.state === "signed" ? "" : (r.txnId ?? "");
  documents.value = null;
  status.value = await props.apply.status(id);
});
</script>

<template>
  <section class="view">
    <button type="button" class="link" @click="emit('back')">‹ Back</button>
    <h1>Open a savings account</h1>
    <template v-if="step === 'identity'">
      <div class="card list">
        <div v-for="(s, i) in ['Share who you are', 'Answer a few questions', 'Sign on this phone']" :key="s" class="item"><span class="dot">{{ i + 1 }}</span><strong class="grow">{{ s }}</strong></div>
      </div>
      <p class="muted">First share who you are from your wallet: your name, date of birth, gender, address and masked UID from your Aadhaar credential. Nothing else is shared.</p>
      <button type="button" class="primary" data-test="share-identity" :disabled="busy" @click="share">Share from my wallet</button>
      <p v-if="notice" class="muted" data-test="declined">{{ notice }}</p>
    </template>
    <PresentationConsent v-else-if="step === 'consent' && asked" :request="asked" :busy="busy" @approve="approve" @decline="decline" />
    <template v-else-if="step === 'form'">
      <p class="muted" data-test="shared">Identity shared{{ shared?.simulated ? " (simulated)" : "" }}.</p>
      <FormioForm :definition="form" :busy="busy" :filled="shared?.simulated ? SAMPLE : undefined" @submit="submit" />
    </template>
    <template v-else-if="status">
      <div class="card signed" data-test="application" :data-status="status.status">
        <span class="tick" :class="{ wait: !OPEN.has(status.status), no: status.status === 'REJECTED' }" aria-hidden="true"><svg viewBox="0 0 24 24"><path :d="status.status === 'REJECTED' ? 'M7 7l10 10M17 7 7 17' : OPEN.has(status.status) ? 'm5 13 4 4L19 7' : 'M12 7v5l3 2M12 3a9 9 0 1 0 0 18 9 9 0 0 0 0-18'" /></svg></span>
        <h2>{{ STAGE[status.status] ?? "We have your application" }}</h2>
        <p v-if="status.message" data-test="message">Prove your mobile number: this phone sends “{{ status.message.text }}” to {{ status.message.to }} from the SIM of the number you gave. In this demo the phone network is simulated and no message leaves your phone.</p>
        <p v-else-if="status.status === 'AWAITING_REVIEW'">A bank officer is looking at your application.</p>
        <p v-else-if="status.status === 'AWAITING_VCIP'">A bank officer will call you for video KYC.</p>
        <p v-else-if="status.status === 'CAPPED'">It has limits until you complete video KYC within a year. Sign the account documents to ask for the call.</p>
        <p v-if="status.reason" class="error">{{ status.reason }}</p>
        <p v-if="pending" data-test="signing">Your signature is on its way. Refresh in a moment.</p>
        <p v-else-if="status.toSign === false && status.status === 'AWAITING_VCIP'" data-test="signed">You have signed the account documents.</p>
        <p class="hash">Reference {{ status.applicationId }}{{ status.simulated ? " (simulated)" : "" }}</p>
      </div>
      <div v-if="documents" class="card" data-test="documents">
        <pre class="wrap">{{ documents.text }}</pre>
        <button type="button" class="primary" data-test="sign" :disabled="busy" @click="sign">Sign these documents</button>
        <button type="button" :disabled="busy" @click="documents = null">Not now</button>
      </div>
      <button v-else-if="status.toSign && !pending" type="button" class="primary" data-test="read-documents" :disabled="busy" @click="read">Read and sign the account documents</button>
      <button v-if="status.message" type="button" class="primary" data-test="send-message" :disabled="busy" @click="prove">Send the message (simulated)</button>
      <button type="button" :disabled="busy" @click="refresh">Refresh</button>
    </template>
    <p v-if="error" class="error" role="alert">{{ error }}</p>
  </section>
</template>

<style scoped>
.wrap { white-space: pre-wrap; overflow-wrap: anywhere; font: inherit; }
</style>
