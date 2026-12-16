package observation

import (
	"encoding/json"
	"errors"
	"fmt"
	"math/big"
	"strconv"
	"strings"
)

// decimalNumber 用十进制整数系数与小数位表示 JSON 数值，避免 float64 舍入破坏六小数位契约。
type decimalNumber struct {
	coefficient *big.Int
	scale       int
}

func parseDecimal(raw string) (decimalNumber, error) {
	if raw == "" || len(raw) > 256 {
		return decimalNumber{}, errors.New("number is empty or too long")
	}
	negative := false
	if raw[0] == '-' || raw[0] == '+' {
		negative = raw[0] == '-'
		raw = raw[1:]
	}
	if raw == "" {
		return decimalNumber{}, errors.New("number has no digits")
	}
	mantissa := raw
	exponent := 0
	if index := strings.IndexAny(raw, "eE"); index >= 0 {
		if strings.IndexAny(raw[index+1:], "eE") >= 0 {
			return decimalNumber{}, errors.New("number has multiple exponents")
		}
		mantissa = raw[:index]
		var err error
		exponent, err = strconv.Atoi(raw[index+1:])
		if err != nil || exponent < -10000 || exponent > 10000 {
			return decimalNumber{}, errors.New("number exponent is invalid or too large")
		}
	}
	parts := strings.Split(mantissa, ".")
	if len(parts) > 2 || (len(parts) == 2 && parts[1] == "") {
		return decimalNumber{}, errors.New("number has an invalid decimal point")
	}
	whole := parts[0]
	fraction := ""
	if len(parts) == 2 {
		fraction = parts[1]
	}
	digits := whole + fraction
	if digits == "" {
		return decimalNumber{}, errors.New("number has no digits")
	}
	for _, r := range digits {
		if r < '0' || r > '9' {
			return decimalNumber{}, errors.New("number contains a non-decimal digit")
		}
	}
	coefficient, ok := new(big.Int).SetString(digits, 10)
	if !ok {
		return decimalNumber{}, errors.New("number coefficient is invalid")
	}
	if negative {
		coefficient.Neg(coefficient)
	}
	return decimalNumber{coefficient: coefficient, scale: len(fraction) - exponent}.normalized(), nil
}

func (d decimalNumber) normalized() decimalNumber {
	coefficient := new(big.Int).Set(d.coefficient)
	scale := d.scale
	ten := big.NewInt(10)
	for scale > 0 && coefficient.Sign() != 0 {
		quotient, remainder := new(big.Int), new(big.Int)
		quotient.QuoRem(coefficient, ten, remainder)
		if remainder.Sign() != 0 {
			break
		}
		coefficient = quotient
		scale--
	}
	if scale < 0 {
		coefficient.Mul(coefficient, powerOfTen(-scale))
		scale = 0
	}
	if coefficient.Sign() == 0 {
		scale = 0
	}
	return decimalNumber{coefficient: coefficient, scale: scale}
}

func (d decimalNumber) rat() *big.Rat {
	if d.scale == 0 {
		return new(big.Rat).SetInt(d.coefficient)
	}
	return new(big.Rat).SetFrac(new(big.Int).Set(d.coefficient), powerOfTen(d.scale))
}

func (d decimalNumber) fixed() string {
	d = d.normalized()
	sign := ""
	absolute := new(big.Int).Set(d.coefficient)
	if absolute.Sign() < 0 {
		sign = "-"
		absolute.Abs(absolute)
	}
	digits := absolute.String()
	if d.scale == 0 {
		return sign + digits
	}
	if len(digits) <= d.scale {
		digits = strings.Repeat("0", d.scale-len(digits)+1) + digits
	}
	point := len(digits) - d.scale
	return sign + digits[:point] + "." + digits[point:]
}

func powerOfTen(exponent int) *big.Int {
	return new(big.Int).Exp(big.NewInt(10), big.NewInt(int64(exponent)), nil)
}

func parseBoundedNumber(number json.Number, maximum *big.Rat, maxScale int, integerOnly bool) (json.Number, error) {
	decimal, err := parseDecimal(number.String())
	if err != nil {
		return "", err
	}
	if decimal.coefficient.Sign() < 0 {
		return "", errors.New("value must not be negative")
	}
	if integerOnly && decimal.scale != 0 {
		return "", errors.New("value must be an integer")
	}
	if decimal.scale > maxScale {
		return "", fmt.Errorf("value has more than %d fractional digits", maxScale)
	}
	if decimal.rat().Cmp(maximum) > 0 {
		return "", fmt.Errorf("value exceeds %s", maximum.RatString())
	}
	return json.Number(decimal.fixed()), nil
}

// percentageFromCounts 用整数算术执行四舍五入，输出最多四位小数，不经过浮点近似。
func percentageFromCounts(errorCount, totalCount json.Number) (json.Number, error) {
	errorsDecimal, err := parseDecimal(errorCount.String())
	if err != nil || errorsDecimal.coefficient.Sign() < 0 || errorsDecimal.scale != 0 {
		return "", errors.New("error_count must be a non-negative integer")
	}
	totalDecimal, err := parseDecimal(totalCount.String())
	if err != nil || totalDecimal.coefficient.Sign() <= 0 || totalDecimal.scale != 0 {
		return "", errors.New("total_count must be a positive integer")
	}
	if errorsDecimal.coefficient.Cmp(totalDecimal.coefficient) > 0 {
		return "", errors.New("error_count must not exceed total_count")
	}
	// (errors / total) * 100 * 10000，余数达到一半时进一。
	numerator := new(big.Int).Mul(errorsDecimal.coefficient, big.NewInt(1_000_000))
	quotient, remainder := new(big.Int), new(big.Int)
	quotient.QuoRem(numerator, totalDecimal.coefficient, remainder)
	if new(big.Int).Lsh(remainder, 1).Cmp(totalDecimal.coefficient) >= 0 {
		quotient.Add(quotient, big.NewInt(1))
	}
	result := decimalNumber{coefficient: quotient, scale: 4}.normalized()
	if result.rat().Cmp(big.NewRat(100, 1)) > 0 {
		return "", errors.New("calculated error rate exceeds 100")
	}
	return json.Number(result.fixed()), nil
}
