# A copy of the app for the film: the same screens and logic as the build people install, without the demo's prefilled
# values, its labels and its shortcuts. Illustrative names replace "Example" ones. Nothing here goes into an app that ships.
import re,shutil,os,sys
A=sys.argv[1];O=sys.argv[2]
shutil.rmtree(O,ignore_errors=True);os.makedirs(O)
for d in ('src',): shutil.copytree(f'{A}/{d}',f'{O}/{d}',ignore=shutil.ignore_patterns('__tests__','*.test.ts'))
for f in ('offermate.html','vite.config.ts','tsconfig.json','package.json'): shutil.copy(f'{A}/{f}',O)
if os.path.isdir(f'{A}/public'): shutil.copytree(f'{A}/public',f'{O}/public')
os.symlink(f'{A}/node_modules',f'{O}/node_modules')
def ed(p,*ab):
    p=f'{O}/{p}';s=open(p).read()
    for a,b in ab:
        assert a in s,(p,a[:80]);s=s.replace(a,b)
    open(p,'w').write(s)
o='src/offermate/'
ed('vite.config.ts',('server: { port: 1420, strictPort: true, fs: { allow: [".", "../../verticals"] } }','server: { port: 1420, strictPort: true, hmr: false, fs: { strict: false } }'))
ed(o+'api.ts',('me: SAMPLE_PERSON, ',''))
ed(o+'fake.ts',('(simulated)',''),('Sample Electricity ','City Power'),('Sample Water Board ','City Water Board'),('Sample Broadband ','Home Fibre'),
  ('bills: bills.map(billView), simulated: true','bills: bills.map(billView), simulated: false'),('withdrawals: copy(withdrawals.slice(0, 10)), simulated: true','withdrawals: copy(withdrawals.slice(0, 10)), simulated: false'),
  ('receipt: `SIM-','receipt: `BP-'),('"Sample Shopper", line: "12, Example Street"','"Neha Rao", line: "8, Garden View"'),('pincode: "100001"','pincode: "500081"'),('phone: "9000000001"','phone: "9812345670"'),('emi: emi(), sample: true','emi: emi(), sample: false'),
  ('notes: ["Demo record: made in this app, not signed by anyone."]','notes: []'))
b=O+'/'+o+'demoBookings.ts';s=open(b).read()
for x,y in [('Example Air 214','IndoSky 214'),('Example Air 288','IndoSky 288'),('Sample Jet 507','Meridian Jet 507'),('Sample Express','Coastal Express'),('Example Travels','Sahyadri Travels'),('Sample Coaches','Konkan Coaches'),('Example Bay Hotel','Blue Bay Hotel'),('Sample Suites','Palm Suites'),('Cosy Example Rooms','Cosy Corner Rooms'),('Sample Cinema','Regal Cinema'),('The Example Table','The Long Table'),('Sample Rooftop Kitchen','Rooftop Kitchen'),('Example Mobile,','Mobile plan,'),('Sample DTH,','DTH,'),('Example Fibre,','Home Fibre,'),('Example Power Company','City Power'),('Sample City Gas','City Gas'),('Sample Water Board','City Water Board')]:
    assert x in s,x;s=s.replace(x,y)
open(b,'w').write(s)
ed(o+'demo.ts',(' This one is simulated: no real bank, biller or money.',''))
ed(o+'ui/PromptSheet.vue',('Demo: no real card, no money moves.','Only you can do this. Your agents never can.'))
w=O+'/'+o+'views/Welcome.vue';s=open(w).read();s=re.sub(r'auth\.kind === "sample" \? "[^"]*" : ','',s);open(w,'w').write(s)
ed(o+'views/AccountView.vue',('v-if="app.api.demo" class="om-card tint mt-16','v-if="false" class="om-card tint mt-16'),('Demo: the fingerprint screens are simulated.','Only this phone can approve for you, with your fingerprint.'))
for f in ('ui/DealCard.vue','views/CompareSheet.vue','views/ProductView.vue','views/ReportsView.vue'):
    p=O+'/'+o+f;s=open(p).read();s=re.sub(r'<span v-if="[^"]*example"[^>]*class="[^"]*om-pill[^"]*"[^>]*>Example</span>','',s);s=re.sub(r'(<p v-if="way\.product\.example")[^>]*>[\s\S]*?</p>',r'\1 hidden></p>',s);open(p,'w').write(s)
ed(o+'buying.ts',('app.device.kind === "simulated" ? `Demo: ${storeName(id)} would open in your browser.` : ',''),('`Demo: ${p.store} would open here, and you\'d pay','`${p.store} is open. Pay'))
q=f'{O}/{o}views/OrderDetail.vue';s=open(q).read();s=s.replace('om-card tint dashed mt-12','om-card tint dashed film-hide mt-12');open(q,'w').write(s)
open(f'{O}/{o}ui/PromptSheet.vue','w').write('''<script setup lang="ts">
// Film only: the payment page's own three steps for a card (services/scheme-sim/internal/agentpsp/enrol.go), else one confirmation.
import { computed, ref } from "vue";
import { CreditCard, Fingerprint, KeyRound, ShieldCheck, Smartphone } from "@lucide/vue";
import type { Prompt } from "../demo";
import Sheet from "./Sheet.vue";
const props = defineProps<{ prompt: Prompt }>();
const emit = defineEmits<{ done: [picked: string | null] }>();
const step = ref(props.prompt.choices ? 1 : 0), pan = ref(""), exp = ref(""), code = ref("");
const last4 = computed(() => pan.value.replace(/\\D/g, "").slice(-4));
const shown = computed(() => pan.value.replace(/\\D/g, "").replace(/(.{4})(?=.)/g, "$1 "));
const known = computed(() => props.prompt.choices?.find((c) => c.id === last4.value)?.id ?? props.prompt.choices?.[0]?.id ?? null);
const HEAD = ["", "Add your card", "The code your bank sent you", "A token for your agent", "Create your payment passkey"];
</script>
<template>
  <Sheet :label="step ? HEAD[step] : prompt.title" @close="emit('done', null)">
    <div class="om-prompt">
      <span class="seal"><component :is="step === 1 ? CreditCard : step === 2 ? Smartphone : step === 3 ? ShieldCheck : step === 4 ? KeyRound : Fingerprint" :size="34" :stroke-width="1.6" /></span>
      <h2 class="om-h2">{{ step ? HEAD[step] : prompt.title }}</h2>
      <p class="om-hint m-0">{{ step === 1 ? "Your card number stays here, with the payment service and the card network. The app gets a token, never the number." : step === 2 ? "It checks that the card is yours." : step === 3 ? "The card network has replaced your card number with a token that only your agent can use." : step === 4 ? `Card ending ${last4}. Every purchase on this card needs this passkey, or a budget it has approved.` : prompt.detail }}</p>
    </div>
    <template v-if="step === 1">
      <div class="om-field mt-16"><label for="fc-pan">Card number</label><input id="fc-pan" class="om-input om-num" inputmode="numeric" maxlength="23" :value="shown" @input="pan = ($event.target as HTMLInputElement).value" /></div>
      <div class="om-field"><label for="fc-exp">Expiry (MM/YYYY)</label><input id="fc-exp" v-model="exp" class="om-input om-num" inputmode="numeric" maxlength="7" /></div>
      <button class="om-btn" type="button" @click="step = 2">Add card</button>
    </template>
    <template v-else-if="step === 2">
      <div class="om-field mt-16"><label for="fc-code">6-digit code</label><input id="fc-code" v-model="code" class="om-input code" inputmode="numeric" maxlength="6" /></div>
      <button class="om-btn" type="button" @click="step = 3">Verify</button>
    </template>
    <template v-else-if="step === 3">
      <div class="om-card mt-16" aria-label="Agent token">
        <div class="om-kv"><span>Card</span><b class="om-num">•••• {{ last4 }}</b></div>
        <div class="om-kv"><span>Agent token</span><b class="om-num">•••• 5106</b></div>
        <div class="om-kv"><span>Works for</span><b>Your OfferMate agent</b></div>
        <div class="om-kv"><span>Pays with</span><b>A one-time code each time</b></div>
      </div>
      <button class="om-btn mt-16" type="button" @click="step = 4">Continue</button>
    </template>
    <button v-else class="om-btn mt-16" type="button" @click="emit('done', step === 4 ? known : 'yes')">{{ step === 4 ? "Create passkey" : prompt.yes }}</button>
    <button class="om-btn ghost" type="button" @click="emit('done', null)">Cancel</button>
  </Sheet>
</template>
''')
# the film speaks to the microphone sheet through this door
open(f'{O}/{o}main.ts','a').write('\nimport { useEar } from "./voice";\n(window as never as { __ear: typeof useEar }).__ear = useEar;\nuseEar((window as never as { __films?: never }).__films ?? null);\n')
for f,a,b in [('fake.ts','const activeAllowance = () => (','let month = 0;\n  // the monthly limit starts again each calendar month, as the service counts it\n  const activeAllowance = () => (allowance && month !== (month = new Date(now()).getMonth()) && (allowance.spentMinor = 0), '),
 ('views/LegalSheet.vue','v-if="!termsUrl || !grievance"','v-if="false"'),('views/ReportsView.vue','<button v-if="app.api.demo" type="button" class="om-link mt-8"','<button v-if="false" type="button" class="om-link mt-8"')]:
    t=open(f'{O}/{o}{f}').read();assert a in t,(f,a);open(f'{O}/{o}{f}','w').write(t.replace(a,b,1))
t=open(f'{O}/{o}fake.ts').read();a='  const requireProof = (';assert a in t;open(f'{O}/{o}fake.ts','w').write(t.replace(a,'  setInterval(activeAllowance, 300);\n'+a,1))
print('left:');os.system(f"cd {O}/{o}; grep -rnoE '.{{0,60}}(Demo:|Example<|Skip to|Skip ahead|simulated).{{0,60}}' views ui *.vue *.ts | grep -v '//' | cut -c1-200")
