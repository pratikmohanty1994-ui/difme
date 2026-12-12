// OfferMate (Kaveq DIFME Solutions, "Buy it for Me"): the third app of the edge shell (ADR-042).
import { createApp } from "vue";
import "@fontsource-variable/hanken-grotesk";
import "./offermate.css";
import OfferMateApp from "./OfferMateApp.vue";
import { defaultApi } from "./api";

void defaultApi().then((api) => createApp(OfferMateApp, { api }).mount("#app"));
