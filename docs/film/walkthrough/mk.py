import json
S=[]
def s(i,kick,head,facts,*lines): S.append(dict(id=i,kick=kick,head=head,facts=facts,lines=list(lines)))
s('title','','OfferMate by Kaveq',[],"OfferMate, by Kaveq. Your personal superagent.")
s('open','The whole journey','From the first tap to the last rupee',[],
 "This is the whole journey. From the first tap, to the last rupee.",
 "Meet Asha. She would like to pay less, for everything, and do none of the running around. A perfectly reasonable request.")
s('start','1 · Sign in','In, within a minute',['Mobile number and a one-time code','No password, no Aadhaar number','Shop, earn, or both: she can change it later'],
 "It begins with her mobile number.","A code arrives. She types it, and she's in.",
 "Her name, and what she's here for. To save, to earn, or both. No Aadhaar number. I'd never ask.")
s('setup','2 · Card and address','A card her agent can use safely',['Card networks\' agent tokenisation: the number becomes a network token','The token is tied to her registered agent and her passkey','Each payment needs a code from the network that works once','The app keeps the token\'s reference and the last four digits','ADR-030, ADR-024'],
 "First, a budget. I suggest a safe start. Twenty-five thousand an order, seventy-five thousand a month.",
 "It needs a card. She enters the number on the payment page, never in my app.",
 "Her bank sends a code, to be sure that the card is hers.",
 "Then the card network swaps the number for a token. One made for agents, and tied to me. In anyone else's hands, it's useless.",
 "And she locks it with a payment passkey. Only she can use that. All I keep is the last four digits. I'm discreet that way.",
 "And an address. Only whoever places her order sees it, and only while they place it.")
s('words','3 · The mandate','Her limits, in her own words',['The words are read on the phone and stay there','She signs the limits, not the sentence','Every Visa and Mastercard intent field is shown by name','ADR-042, ADR-030'],
 "Now, the limits. She could tap them in. Or simply say what she wants, as she would to a friend.",
 "I turn that into clear limits, and show each one beside her own words. She signs these, not the sentence.",
 "There is more, for those who like control. Which stores. Which products. A lowest price, a minimum rating, how often, and from which day.",
 "Every limit carries the name that Visa and Mastercard give it, and says who checks it. Light reading, for the committee.")
s('trust','4 · Why it holds','The agent can\'t go past them',[],
 "And why can't I wander past these limits? Five reasons.",
 "One. They're signed by a key that never leaves her phone. Change a single rupee, and the signature breaks.",
 "Two. Her card's passkey approves them. I never see the card number.",
 "Three. The card network checks every payment, twice. Before it gives a code that works once. And again, when the payment is made.",
 "Four. I'm registered with the network, by name, with my own key. Know Your Agent. An agent nobody knows can't pay.",
 "Five. Her bank knows that an agent is paying. And it can still say no.")
s('approve','5 · One approval','Fingerprint, then passkey',['Fingerprint: the phone\'s own key signs the limits','Passkey: the card approves the same limits','After this, no approval for each purchase inside them'],
 "Or she can set every one by hand. Twenty-six stores and services. Twenty-two kinds of product.",
 "So she approves. Once, with her fingerprint. And once, with her passkey.",
 "That's it. I can now shop inside her limits, without calling her out of meetings.")
s('home','6 · Home','Everything she pays for',['One concierge for twelve kinds of purchase','ADR-047, ADR-050'],
 "This is home. What's left to spend this month, and four shortcuts. Compare, plan a trip, savings, and limits.",
 "Shopping, groceries and medicines. Flights, trains, buses and hotels. Movies, dinner and cabs. Recharges, and bills. One superagent, for all of it.",
 "The best prices today, with every offer already worked out. Groceries in minutes. And the stores she already loves.",
 "And behind me, a small team. One finds the offer. One runs the auction. One buys. And one checks the rest of us.")
s('voice','7 · Voice','Just say it',['The speech engine runs on the phone','Indian English 57 MB, Hindi 181 MB','A voice opens screens and asks; it never approves','ADR-048'],
 "Are her hands full? She can simply talk. It understands Indian English, and Hindi.",
 "asha:Book a flight to Goa on Saturday for two people.",
 "It's all heard on the phone itself. Nothing is recorded, and nothing is sent anywhere.",
 "asha:Ok, now approve it.",
 "Nice try. A voice can't approve, pay, or change a limit. That takes her finger.")
s('ask','8 · Ask','A smartwatch with GPS',['Prices, coupons and card offers are worked out on the phone','Ratings count too, and few ratings count for less','ADR-045'],
 "Now, to work. A smartwatch, with GPS. Asha has started running. We shall be supportive.",
 "I check the stores, the coupons and the bank offers. And I come back with one price, with every discount counted.",
 "And four ways to pay less.")
s('ways','8 · Ask','Four ways to pay less',[],
 "One. Her own card, with its offer already worked out.",
 "Two. A buying partner's card. Someone who has the right card buys it for her.",
 "Three. A card she owns, but hasn't added. It could save her even more.",
 "Four. We wait. She names a price, and I watch for it.",
 "Or she does nothing. In fifteen seconds I take the best one, inside her budget. She can always press stop.")
s('browser','9 · Agent checkout','When a store has no door for agents',['Used when a store has no agent connection','A card number for this order only','Pays only on an exact match of the total','ADR-043'],
 "Most stores have no connection for agents. So I go in the way people do. Through the checkout page.",
 "I fill in her address, and a card number made for this order only.",
 "And I pay only if the total is exactly what we agreed. One rupee more, and I walk out.",
 "Done. Ordered with her own card, at the lower price.")
s('partner','10 · Buying partners','Any bank\'s offer, without the card',['Bidding stays open for half a second','Price 60%, track record 25%, speed 15%','If the winner\'s card is declined, the next partner steps in','ADR-042, ADR-049'],
 "Next, noise-cancelling headphones. There's a wedding in the family.",
 "The best offer needs a bank card that Asha doesn't have. This is usually where people sigh, and pay full price.",
 "Not here. Partners who do have that card make an offer for her order. They get half a second. It's brisk.",
 "Four made an offer. The winner had the best mix of price, track record and speed. And the headphones cost three thousand and sixty-four rupees less.")
s('steps','11 · In the open','What the agents did',['Every decision is shown with its reason','Four coupons checked, one used'],
 "Curious how? Every step is written down. Four coupons checked. One used. The other three, politely declined.",
 "Three bank offers compared. The budget checked. The partner's deposit at stake. And her money held, not spent.")
s('order','12 · The order','Every rupee, explained',['The card hold is taken only when the shop takes payment','The partner is paid after delivery and the return window','Proof of purchase: each step sealed to the one before'],
 "The order page hides nothing. The store's price. The coupon. The bank's offer. What the partner earns. Our fee. And what she pays.",
 "The money stays held on her card. The partner is paid only after the parcel arrives, and the return window has closed.",
 "And there's proof. Every step is sealed to the one before. Nobody can quietly change it later. Not even me.")
s('arrive','13 · Delivery','Delivered, and checked',['The carrier\'s signed proof is checked before anyone is paid','All of it, half of it or a quarter can go back'],
 "Two days later, it's delivered. And the courier's signed proof is checked, before anyone gets paid.",
 "Not in love with it? She can send back all of it, or part of it. When the store confirms, the money goes back to her card.",
 "She keeps them. It was a loud wedding.")
s('limit','14 · The limit','What if the agent gets carried away?',['Over the limit, nothing is bought without her','She can raise the budget, or approve this one order'],
 "Now, let's test me. A phone that costs more than her limit.",
 "I stop. I've found it, and I've priced it. But I can't buy it, until she says so.")
s('turn','15 · Your turn','Her codes stay hers',['The agent never reads or types a one-time code','Nothing is charged, and the budget is given back'],
 "An air purifier. And this store asks for a one-time code.",
 "I don't read her codes, and I don't type them. So I stop. Nothing is charged, and her budget gets its money back.",
 "One tap, and she finishes it herself.")
s('watch','16 · Watch the price','She names the price',['Checked every 30 minutes, for 30 days','Never above her price, never outside her budget'],
 "Running shoes. She isn't in a hurry, so she names her price. Ten percent less.",
 "I look every thirty minutes, even when the app is closed. I don't get bored. It's a gift.",
 "And then, the price comes down. I buy them, inside her budget, and tell her afterwards.")
s('compare','17 · Compare','A good product, not just a cheap one',['Filters: rating, number of ratings, the most she\'d pay','Same product, every store, all discounts counted'],
 "Would she rather browse? She can ask for good ratings, from enough people to trust them. Four point nine stars, from seven people, is a family.",
 "Every store, side by side, with offers and delivery already counted.",
 "And on the product page, what comes off the price, and why.")
s('self','18 · Buy it herself','And still earn from it',['The link carries a random number, never a name','Cashback comes from what the store pays us','ADR-046'],
 "If she'd rather buy it at the store herself, she goes there through us.",
 "How does the store know that we sent her? Our link carries a random number. Never her name.")
s('stores','19 · Stores','Live offers, from the banks\' own pages',['Read from the banks\' public offer pages','Each with its terms, its end date and when it was read'],
 "The stores page has live offers, read from the banks' own pages. With the terms, and the date we read them.",
 "Anything with small print is marked, check first. And from any store's own app, she can share a product straight to us.")
s('minutes','20 · In minutes','Groceries and medicines',['Delivery fees are counted in the price','No prescription medicines in the catalogue'],
 "Groceries in minutes, compared across the quick stores. Delivery fee included, because that's where they hide it.",
 "And medicines. Vitamins, first-aid kits, monitors. Nothing that needs a prescription.")
s('travel','21 · Travel','Flights, trains, buses, hotels',['Every departure compared across the sites that sell it','Train tickets stay with her: the railway needs her own account','Cabs and autos come from the open network'],
 "Travel. A work trip to Bengaluru first. Every flight, at every site, sorted by what she'd really pay.",
 "She picks one, and sees every discount. One tap, and I book it.",
 "And there's the ticket, in her name.",
 "With trains, I only advise. The railway wants her own account, so she makes that booking herself.",
 "Buses. Hotels, for two nights or ten. Movies. A table for two. And cabs, from the open network.")
s('trip','22 · Plan a trip','A whole trip, in one go',['Each part is its own purchase, inside the same budget','If one can\'t be booked, the others stay'],
 "Then, Goa. The proper kind of trip. She says where, when, and how much. I plan the lot. The flight, the cab, the hotel, dinner, and the ride back.",
 "Six parts. One total. And each is its own purchase, so if one can't be booked, the others stay.",
 "One tap, and I book them all.")
s('recharge','23 · Recharges and bills','The everyday things',['Mobile, DTH, broadband, electricity, gas, water','A bill has one price, so there is no waiting option'],
 "The everyday things. A full year of mobile recharge. The very same plan, for less.",
 "There's nothing to wait for here, so there are three ways to pay. The best one is marked.")
s('bills','24 · Autopay','Bills that look after themselves',['A monthly limit for each account, agreed in her bank\'s app','Never above the limit; ends whenever she likes','ADR-043'],
 "And some bills should simply look after themselves. She adds the account, once.",
 "She agrees to a monthly limit, in her own bank's app.",
 "Paid. Every month, on time, and never above the limit.")
s('earn','25 · Earn','Her card can earn, too',['Two claims from her wallet: over 18, and a masked ID','Limits, areas and rules, all set by her','A 5% deposit is held while it runs','ADR-042, ADR-047'],
 "Now, the other side. Her card has offers that she never uses. They could be earning.",
 "To become a buying partner, she proves that she's an adult, with a masked ID from her wallet. Never her Aadhaar number.",
 "Then, her rules. Which areas. How much in all, how much an order, and the least she wants to earn.",
 "She can add finer ones. Skip the big orders, say. And test them, before anything is at risk.",
 "A five percent deposit is held while it runs. And the risks are in plain words. Her bank's card terms. Tax. When she's repaid. She reads them, and accepts.",
 "Passkey again, and her agent starts bidding.")
s('own','26 · Cardholder needed','When the store wants the cardholder',['30 minutes to buy it on her own phone','She sees the shopper\'s address for that order only','Nobody shares a code with anybody'],
 "Sometimes, a store wants the cardholder in person. Then the order comes to her phone, with thirty minutes to buy it.",
 "She pays on her own phone, and sees the address for that order only. Nobody shares a code with anybody.")
s('week','27 · A week of earning','Orders won while she was busy',['The purchase comes back with her share after the return window','Her share, by day and by order'],
 "A week later. Order after order, won while she got on with her life. And a share of the discount, on every one.")
s('settled','28 · Settled','The partner is paid',['Return window closed: escrow pays the partner','A partner earns only when the shopper is happy'],
 "And those headphones? The return window has closed, so now the partner is paid. Everyone's happy. Except full price.")
s('reports','29 · Reports','Spent, saved, earned',['Own spending and earning are always kept apart','A statement lists every order with its date'],
 "The reports. What she spent, what she saved, and what it would have cost without us. A number I'm rather proud of.",
 "And, kept apart, what her card earned. Day by day, with a statement for her accountant.")
s('cash','30 · Cashback','Her share, in her hands',['Added once the store confirms the order','Sent to her own UPI ID','ADR-046'],
 "Remember the shoes that she bought herself? The store saw the order. And after the return period, it confirmed it.",
 "The store paid us, so we share it with her. And she sends it to her own UPI.")
s('control','31 · Mandates','Every permission, in one place',['Give, change, pause, resume, renew, end','Every step is dated, with what was bought under it'],
 "Everything she has ever allowed lives in one place. For herself. And, separately, for others.",
 "Pause it, and nothing can be bought. Resume it, when she's ready.",
 "The full history. When it was signed, paused, and used. And every single thing bought under it.",
 "Change it, or end it. Ending takes one tap, and a fingerprint. No farewell email.")
s('account','32 · Account','Her cards, her list, her rules',['Cards, addresses, bills and notifications','What we keep about her, in plain words'],
 "Cards, addresses, bills, and every notification. Add one, remove one. It's her list.",
 "And the help page says, in plain words, how a purchase works, what we keep about her, and where to complain.")
s('end','','Save on what you buy. Earn on what others buy.',[],
 "So that's the journey. Asha asked. She set the limits. And she kept the difference.",
 "She saves on what she buys. She earns on what others buy. And I do the running.",
 "OfferMate, by Kaveq.")
json.dump(S,open('script.json','w'),indent=1,ensure_ascii=False)
L=[l for x in S for l in x['lines']];print(len(S),len(L),sum(len(l.split()) for l in L))
