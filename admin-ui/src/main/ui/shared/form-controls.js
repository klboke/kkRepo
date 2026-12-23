import { bindPickers } from "./picker.js";

function passwordControl(input) {
  const field = document.createElement("div");
  field.className = "credential-field";
  input.replaceWith(field);
  const button = document.createElement("button");
  button.type = "button";
  button.className = "credential-toggle";
  button.setAttribute("aria-controls", input.id);
  function mask(hidden) {
    input.type = hidden ? "password" : "text";
    button.setAttribute("aria-label", hidden ? "Show password" : "Hide password");
    button.title = hidden ? "Show password" : "Hide password";
    button.textContent = hidden ? "Show" : "Hide";
  }
  mask(true);
  field.append(input, button);
  button.addEventListener("click", event => {
    event.preventDefault();
    if (!input.disabled) mask(input.type !== "password");
  });
  field.addEventListener("focusout", event => {
    if (!field.contains(event.relatedTarget) && input.type !== "password") mask(true);
  });
}

export function bindFormControls() {
  bindPickers();
  document.querySelectorAll('.view input[type="password"][autocomplete="new-password"]').forEach(passwordControl);
}
