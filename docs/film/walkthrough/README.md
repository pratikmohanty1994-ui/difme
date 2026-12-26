# The OfferMate walkthrough

The whole app in one film, for the team: 36 parts with chapters, from the first tap to cashback. It is filmed from the app's own screens.

The film uses a **copy** of the app, made by `film_app.py`. The copy has nothing filled in beforehand, no "Example" marks, and no buttons that skip time; the card is added on the payment page's own steps. Prices, people and orders are made up, and the film says so on every screen. Neither the app nor its demo is changed.

| Step | Command |
|---|---|
| Copy the app | `python3 film_app.py ../../../edge/app app`, then `VITE_OFFERMATE=demo npx vite --port 5199 --strictPort` in `app` |
| Script | `python3 mk.py` writes `script.json`: each part's heading, notes and spoken lines |
| Voice | `CHATTERBOX=<weights> python3 say.py` with a reference recording `ref.wav`; the shopper's two lines are separate files |
| Check the voice | `python3 hear.py` writes down what is really said, and `dur.json` |
| Rehearse | `node record.cjs dry` leaves one picture a line in `x/` and lists what it did not find |
| Film | `node record.cjs`, with nothing else running |
| Join | `bash mux.sh` cuts long pauses, adds music, subtitles and chapters |

`fonts.css` holds the font faces for the stage, Inter and Playfair Display, both under the SIL Open Font License. Films, voices and fonts are not kept here.
