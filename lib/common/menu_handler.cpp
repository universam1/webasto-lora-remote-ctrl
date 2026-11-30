#include "menu_handler.h"

MenuHandler::MenuHandler() = default;

void MenuHandler::begin(uint8_t pin)
{
  buttonPin = pin;
  pinMode(buttonPin, INPUT);
  lastButtonMs = millis();
}

bool MenuHandler::readButton()
{
  // GPIO0 is pulled high by default on ESP32, button pulls it to ground
  // So button press = LOW
  return !digitalRead(buttonPin);
}

void MenuHandler::update()
{
  uint32_t now = millis();
  bool buttonPressed = readButton();

  // Debounce
  if (buttonPressed != buttonWasPressed)
  {
    if (now - lastButtonMs >= DEBOUNCE_MS)
    {
      buttonWasPressed = buttonPressed;
      lastButtonMs = now;

      if (buttonWasPressed)
      {
        // Button just pressed
        buttonPressStartMs = now;
        longPressTriggered = false;  // Reset long press flag

        // Hidden: nothing yet. A short press requests the next page, holding opens the menu.
      }
      else
      {
        // Button just released
        uint32_t pressDuration = now - buttonPressStartMs;

        if (currentState == MenuState::Hidden)
        {
          if (!longPressTriggered && pressDuration < LONG_PRESS_MS)
            pageRequested = true;
        }
        else if (currentState == MenuState::Visible)
        {
          // If long press was already triggered while holding, do nothing on release
          if (!longPressTriggered && pressDuration < LONG_PRESS_MS)
          {
            // Short press: move to next menu item
            selectedItem = static_cast<MenuItem>(
                rt::menuMaskNext(visibleMask, kCount, static_cast<uint8_t>(selectedItem)));
            menuShowTimeMs = now;  // Reset timeout
          }
        }
      }
    }
  }

  // Hidden and held long enough: open the menu. The release of this press does nothing.
  if (buttonWasPressed && currentState == MenuState::Hidden && !longPressTriggered &&
      now - buttonPressStartMs >= LONG_PRESS_MS)
  {
    longPressTriggered = true;
    show();
  }

  // Check for long press WHILE button is held (trigger during hold, not on release)
  if (buttonWasPressed && currentState == MenuState::Visible && !longPressTriggered)
  {
    uint32_t pressDuration = now - buttonPressStartMs;
    if (pressDuration >= LONG_PRESS_MS)
    {
      // Long press threshold reached while holding: activate immediately
      longPressTriggered = true;
      itemActivated = true;
      hide();
    }
  }

  // Check for menu timeout
  if (currentState == MenuState::Visible)
  {
    if (isTimedOut())
    {
      hide();
    }
  }
}

// Returns how far along the long press we are (0.0 to 1.0)
float MenuHandler::getLongPressProgress() const
{
  if (!buttonWasPressed || currentState != MenuState::Visible || longPressTriggered)
    return 0.0f;
  
  uint32_t pressDuration = millis() - buttonPressStartMs;
  if (pressDuration >= LONG_PRESS_MS)
    return 1.0f;
  
  return static_cast<float>(pressDuration) / static_cast<float>(LONG_PRESS_MS);
}

void MenuHandler::show()
{
  currentState = MenuState::Visible;
  menuShowTimeMs = millis();
  selectedItem = static_cast<MenuItem>(rt::menuMaskFirst(visibleMask, kCount));  // first visible item
}

void MenuHandler::hide()
{
  currentState = MenuState::Hidden;
  menuShowTimeMs = 0;
}

bool MenuHandler::isTimedOut() const
{
  if (currentState != MenuState::Visible || menuShowTimeMs == 0)
    return false;

  return (millis() - menuShowTimeMs) > MENU_TIMEOUT_MS;
}
