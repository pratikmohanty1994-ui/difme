<script setup lang="ts">
// Open a savings account (ADR-035 §1): share your identity from the wallet (OpenID4VP, the Aadhaar VC claims the
// account_opening purpose asks for), then the Form.io application from the account-open pack. The bank takes your
// verified name and identity from the presentation; the form never asks for an Aadhaar number.
import { ref } from "vue";
import definition from "../../../../verticals/account-open/forms/application.form.json";
import FormioForm from "../forms/FormioForm.vue";
import type { FormioDefinition, Submission } from "../forms/formio";
import type { ApplyApi, ApplicationStatus, Presentation } from "../apply";
import type { CredentialApi } from "../credentials";

const props = defineProps<{ apply: ApplyApi; credentials: CredentialApi }>();
const emit = defineEmits<{ back: [] }>();

const form = definition as FormioDefinition;
const step = ref<"identity" | "form" | "done">("identity");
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
  if (!props.credentials.answer) throw new Error("this wallet cannot answer a presentation request yet");
  request.value = await props.apply.presentation();
  const a = await props.credentials.answer(request.value.authorizationRequest);
  responseCode.value = a.responseCode;
  shared.value = a;
  step.value = "form";
});

const submit = (data: Submission) => run(async () => {
  const { applicationId } = await props.apply.submit(request.value!.requestId, responseCode.value, data);
  status.value = await props.apply.status(applicationId);
  step.value = "done";
});

const refresh = () => run(async () => {
  status.value = await props.apply.status(status.value!.applicationId);
});
</script>

<template>
  <section class="view">
    <button type="button" class="link" @click="emit('back')">‹ Back</button>
    <h1>Open a savings account</h1>
    <template v-if="step === 'identity'">
      <p>First share who you are from your wallet: your name, date of birth, gender, address and masked UID from your Aadhaar credential. Nothing else is shared.</p>
      <button type="button" class="primary" data-test="share-identity" :disabled="busy" @click="share">Share from my wallet</button>
    </template>
    <template v-else-if="step === 'form'">
      <p class="muted" data-test="shared">Identity shared{{ shared?.simulated ? " (simulated)" : "" }}.</p>
      <FormioForm :definition="form" :busy="busy" @submit="submit" />
    </template>
    <template v-else-if="status">
      <div class="card" data-test="application">
        <div class="muted">Application {{ status.applicationId }}{{ status.simulated ? " (simulated)" : "" }}</div>
        <div class="big">{{ status.status }}</div>
        <p v-if="status.status === 'AWAITING_VCIP'">A bank officer will call you for video KYC; sign the account documents when the app asks.</p>
        <p v-else-if="status.status === 'CAPPED'">Your account is open with limits until you complete video KYC within a year.</p>
        <p v-if="status.reason" class="error">{{ status.reason }}</p>
      </div>
      <button type="button" :disabled="busy" @click="refresh">Refresh</button>
    </template>
    <p v-if="error" class="error" role="alert">{{ error }}</p>
  </section>
</template>
