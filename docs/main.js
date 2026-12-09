(() => {
  const status = document.querySelector(".copy-status");
  const buttons = document.querySelectorAll(".copy-button[data-copy]");

  if (!buttons.length) return;

  const setStatus = (message) => {
    if (!status) return;
    status.textContent = message;
  };

  const fallbackCopy = (text) => {
    const field = document.createElement("textarea");
    field.value = text;
    field.setAttribute("readonly", "");
    field.style.position = "fixed";
    field.style.top = "0";
    field.style.left = "-9999px";
    field.style.opacity = "0";
    document.body.appendChild(field);
    field.select();
    field.setSelectionRange(0, field.value.length);
    const copied = document.execCommand("copy");
    field.remove();
    return copied;
  };

  buttons.forEach((button) => {
    const icon = button.querySelector("svg");
    const label = button.querySelector(".button-label");
    const defaultLabel = label ? label.textContent : button.textContent.trim();
    let resetTimer;

    const showCopied = () => {
      button.classList.add("is-copied");
      if (label) {
        label.textContent = "Copied";
      } else {
        button.textContent = "Copied";
      }
      clearTimeout(resetTimer);
      resetTimer = window.setTimeout(() => {
        button.classList.remove("is-copied");
        if (label) {
          label.textContent = defaultLabel;
        } else {
          button.textContent = defaultLabel;
        }
      }, 2200);
    };

    button.addEventListener("click", async () => {
      const text = button.getAttribute("data-copy") || "";
      if (!text) return;

      try {
        if (navigator.clipboard && window.isSecureContext) {
          await navigator.clipboard.writeText(text);
        } else if (!fallbackCopy(text)) {
          throw new Error("copy failed");
        }
        showCopied();
        setStatus("Repository URL copied. Paste it into Mihon's extension repositories.");
      } catch (error) {
        setStatus("Could not copy automatically. Select the repository URL and copy it manually.");
      }
    });
  });
})();
