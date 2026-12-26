<script setup lang="ts">
// Renders a Form.io JSON definition (formio.ts): the supported components only, validated as Form.io does.
import { computed, reactive, ref } from "vue";
import { contentText, initial, options, submission, unsupported, validate, type FormioDefinition, type Submission } from "./formio";

const props = defineProps<{ definition: FormioDefinition; busy?: boolean; filled?: Submission }>();
const emit = defineEmits<{ submit: [data: Submission] }>();

const data = reactive<Submission>({ ...initial(props.definition), ...props.filled });
const errors = ref<Record<string, string>>({});
const missing = computed(() => unsupported(props.definition));

function send() {
  errors.value = validate(props.definition, data);
  if (Object.keys(errors.value).length === 0) emit("submit", submission(props.definition, data));
}
</script>

<template>
  <div class="formio-host">
  <p v-if="missing.length" class="error" role="alert">This form uses components the app cannot show: {{ missing.join(", ") }}</p>
  <form v-else class="card formio" data-test="formio" novalidate @submit.prevent="send">
    <template v-for="c in definition.components" :key="c.key">
      <p v-if="c.type === 'content'" class="muted">{{ contentText(c) }}</p>
      <div v-else-if="c.type === 'textfield'" class="field">
        <label :for="`f-${c.key}`">{{ c.label }}</label>
        <input :id="`f-${c.key}`" v-model="data[c.key] as string" :name="c.key" :maxlength="c.validate?.maxLength" :inputmode="c.key === 'mobile' ? 'numeric' : undefined" :aria-invalid="!!errors[c.key]" />
      </div>
      <div v-else-if="c.type === 'select'" class="field">
        <label :for="`f-${c.key}`">{{ c.label }}</label>
        <select :id="`f-${c.key}`" v-model="data[c.key] as string" :name="c.key" :aria-invalid="!!errors[c.key]">
          <option value="" disabled>Choose…</option>
          <option v-for="o in options(c)" :key="o.value" :value="o.value">{{ o.label }}</option>
        </select>
        <small v-if="c.description" class="muted">{{ c.description }}</small>
      </div>
      <fieldset v-else-if="c.type === 'radio'" class="field" :aria-invalid="!!errors[c.key]">
        <legend>{{ c.label }}</legend>
        <label v-for="o in options(c)" :key="o.value" class="choice">
          <input v-model="data[c.key] as string" type="radio" :name="c.key" :value="o.value" /> {{ o.label }}
        </label>
      </fieldset>
      <label v-else-if="c.type === 'checkbox'" class="choice">
        <input v-model="data[c.key] as boolean" type="checkbox" :name="c.key" :aria-invalid="!!errors[c.key]" /> {{ c.label }}
      </label>
      <button v-else-if="c.type === 'button'" class="primary" type="submit" :disabled="busy">{{ c.label }}</button>
      <p v-if="errors[c.key]" class="error" role="alert" :data-test="`err-${c.key}`">{{ errors[c.key] }}</p>
    </template>
  </form>
  </div>
</template>
