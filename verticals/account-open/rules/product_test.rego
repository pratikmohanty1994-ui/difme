package difme.account.product_test

import data.difme.account.product
import rego.v1

# opa test verticals/account-open/rules verticals/account-open/catalogue.json: the file is loaded at the data root
catalogue := data.products

bounds := {"min_interest_bps": 300, "max_amb_minor": 1000000, "upi_required": true}

plus := {"code": "difme-sb-plus", "interest_bps": 350, "amb_minor": 1000000, "upi": true}

test_within_bounds if {
	product.allow with input as {"bounds": bounds, "product": plus, "catalogue": catalogue}
}

test_interest_too_low if {
	d := product.deny with input as {"bounds": bounds, "product": {"code": "difme-sb-basic", "interest_bps": 250, "amb_minor": 0, "upi": true}, "catalogue": catalogue}
	d == {"product_interest_below_mandate"}
}

test_amb_and_upi if {
	d := product.deny with input as {"bounds": bounds, "product": {"code": "difme-sb-passbook", "interest_bps": 400, "amb_minor": 50000, "upi": false}, "catalogue": catalogue}
	d == {"product_upi_missing"}
	d2 := product.deny with input as {"bounds": bounds, "product": {"code": "difme-sb-max", "interest_bps": 600, "amb_minor": 10000000, "upi": true}, "catalogue": catalogue}
	d2 == {"product_amb_above_mandate"}
}

test_terms_must_match_the_catalogue if {
	better := object.union(plus, {"interest_bps": 900})
	d := product.deny with input as {"bounds": bounds, "product": better, "catalogue": catalogue}
	d == {"product_not_in_catalogue"}
	d2 := product.deny with input as {"bounds": bounds, "product": object.union(plus, {"code": "other"}), "catalogue": catalogue}
	d2 == {"product_not_in_catalogue"}
}
