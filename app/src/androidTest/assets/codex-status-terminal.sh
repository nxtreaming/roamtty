#!/bin/bash
# A phone-width Codex /status card with the real prompt's dim placeholder and wrapped Session field.
rm -f -- "$0"
trap 'stty sane' EXIT
stty -echo -icanon min 1 time 0
status_card() {
    printf '\r\n  >_ OpenAI Codex (v0.172.0)\r\n  Model: GPT-5.5\r\n  Directory: /shared\r\n'
    printf '  Session:\r\n    %s\r\n    %s\r\n\r\n' "${1:0:23}" "${1:23}"
}
prompt() {
    printf '\r\033[2K› %s' "$draft"
    if [ -z "$draft" ]; then
        printf '\033[2mAsk Codex to do anything\033[0m\r\033[2C'
    fi
}
status_card 11111111-aaaa-4321-abcd-123456789012
printf 'E2E_CODEX_STATUS_READY\r\n'
draft=
submitted=0
prompt
while IFS= read -rsn1 key; do
    case "$key" in
        '') if [ "$draft" = '/status' ]; then
                status_card 22222222-bbbb-4321-abcd-123456789012
                submitted=$((submitted + 1))
                printf 'E2E_STATUS_SUBMITTED_%d\r\n' "$submitted"
            fi
            draft= ;;
        $'\025') draft= ;;
        /) sleep 1.8; draft+="$key" ;; # Simulate a busy TUI or a link with delayed echo.
        *) draft+="$key" ;;
    esac
    prompt
done
