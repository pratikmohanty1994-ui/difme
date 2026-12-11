package mf

import "time"

// NAV applicability for purchases, as SEBI's FAQs for Mutual Fund Investors (Sep 2024, Q5) set it out:
//
//   - Liquid and overnight funds, cut-off 1.30 pm: application received up to the cut-off on a day and funds available
//     for utilisation before it, the closing NAV of the day immediately preceding the day of receipt; received after
//     it with funds available the same day, the closing NAV of the day immediately preceding the next business day;
//     funds not available, the closing NAV of the day immediately preceding the day the funds are available.
//   - Other schemes, cut-off 3.00 pm: application received and funds available before the cut-off, the closing NAV of
//     that day; after it, the next business day's; funds not available, the closing NAV of the day the funds are
//     available.
//
// The later of receipt and funds availability decides. Simulated: business days are Monday to Friday (no holiday
// calendar), and every date has the scheme's one fixed NAV, so the date is recorded but the price does not move.

func liquidLike(sc Scheme) bool {
	return sc.Category == "Debt: Liquid" || sc.Category == "Debt: Overnight"
}

func cutOffText(sc Scheme) string {
	if liquidLike(sc) {
		return "purchases: cut-off 1.30 pm IST; previous day's closing NAV when the application and funds are in by then"
	}
	return "purchases: cut-off 3.00 pm IST; the same day's closing NAV when the application and funds are in by then"
}

func businessDay(d time.Time) bool { return d.Weekday() != time.Saturday && d.Weekday() != time.Sunday }

func day(t time.Time) time.Time {
	t = t.In(ist)
	return time.Date(t.Year(), t.Month(), t.Day(), 0, 0, 0, 0, ist)
}

func nextBusinessDay(d time.Time) time.Time {
	for d = d.AddDate(0, 0, 1); !businessDay(d); d = d.AddDate(0, 0, 1) {
	}
	return d
}

// NAVDate is the date whose closing NAV applies to a purchase received at applied with funds available at funds.
func NAVDate(sc Scheme, applied, funds time.Time) time.Time {
	t := applied
	if funds.After(t) {
		t = funds
	}
	t = t.In(ist)
	d := day(t)
	if liquidLike(sc) {
		if businessDay(d) && !t.After(d.Add(13*time.Hour+30*time.Minute)) {
			return d.AddDate(0, 0, -1)
		}
		return nextBusinessDay(d).AddDate(0, 0, -1)
	}
	if businessDay(d) && t.Before(d.Add(15*time.Hour)) {
		return d
	}
	return nextBusinessDay(d)
}
